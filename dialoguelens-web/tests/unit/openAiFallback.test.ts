import { afterEach, describe, expect, it } from 'vitest';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createServer, type ServerHandle } from '../../server/index.js';
import {
  OpenAiFallbackTranslationProvider,
  extractResponsesOutputText,
  type OpenAiResponsesTransport,
} from '../../server/openAiFallbackProvider.js';

const handles: ServerHandle[] = [];
const tempDirs: string[] = [];

async function makeTempDir(): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'dl-openai-test-'));
  tempDirs.push(dir);
  return dir;
}

afterEach(async () => {
  while (handles.length > 0) {
    const h = handles.pop();
    if (h) await h.close();
  }
  while (tempDirs.length > 0) {
    const d = tempDirs.pop();
    if (d) await fs.rm(d, { recursive: true, force: true });
  }
});

describe('OpenAI Subtitle Fallback Backend & Server-Enforced Spending Cap', () => {
  it('returns 503 openai_unconfigured when OPENAI_API_KEY is unset and enforces owner token auth', async () => {
    const dir = await makeTempDir();
    const handle = await createServer({
      dbPath: path.join(dir, 'test.sqlite'),
      uploadDir: path.join(dir, 'uploads'),
      apiToken: 'owner-secret-token',
      openAiApiKey: '',
      autoStartWorker: false,
    });
    handles.push(handle);

    // 1. Wrong token rejected with 401
    const unauthStatus = await handle.app.inject({
      method: 'GET',
      url: '/api/ai/openai-fallback/status',
      headers: { authorization: 'Bearer wrong-token' },
    });
    expect(unauthStatus.statusCode).toBe(401);

    // 2. Authorized status reports configured=false and default cap
    const authStatus = await handle.app.inject({
      method: 'GET',
      url: '/api/ai/openai-fallback/status',
      headers: { 'x-dialoguelens-token': 'owner-secret-token' },
    });
    expect(authStatus.statusCode).toBe(200);
    expect(authStatus.json()).toMatchObject({
      configured: false,
      spentUsd: 0,
      capReached: false,
    });

    // 3. Translate without OPENAI_API_KEY returns 503 openai_unconfigured
    const translateRes = await handle.app.inject({
      method: 'POST',
      url: '/api/ai/openai-fallback/translate',
      headers: { authorization: 'Bearer owner-secret-token' },
      payload: {
        sourceLanguage: 'Japanese',
        targetLanguage: 'English',
        lines: [{ id: 'cue_1', sourceText: '待って！', startTimeMs: 1000, endTimeMs: 2500 }],
      },
    });
    expect(translateRes.statusCode).toBe(503);
    expect(translateRes.json()).toMatchObject({
      code: 'openai_unconfigured',
    });
  });

  it('calls structured Responses schema, preserves original cue IDs, tracks spend in SQLite, and blocks pre-flight at cap', async () => {
    const dir = await makeTempDir();
    let transportCalls = 0;
    let capturedJsonSchemaStrict = false;
    let capturedInputText = '';

    const fakeTransport: OpenAiResponsesTransport = {
      async createStructuredResponse(params) {
        transportCalls++;
        capturedJsonSchemaStrict = params.jsonSchema.additionalProperties === false;
        capturedInputText = params.inputText;
        return {
          modelUsed: 'gpt-4o-mini',
          usage: { inputTokens: 10_000, outputTokens: 5_000 },
          // gpt-4o-mini: (10k/1M)*0.15 + (5k/1M)*0.60 = 0.0015 + 0.0030 = $0.0045
          rawJsonText: JSON.stringify({
            lines: [
              {
                id: 'cue_1',
                naturalTranslation: 'Wait a second!',
                literalTranslation: 'Wait a little!',
                romanization: 'Chotto matte!',
                culturalNote: '',
              },
              {
                id: 'hallucinated_extra_id',
                naturalTranslation: 'Should be filtered out',
                literalTranslation: '',
                romanization: '',
                culturalNote: '',
              },
            ],
          }),
        };
      },
    };

    const handle = await createServer({
      dbPath: path.join(dir, 'cap.sqlite'),
      uploadDir: path.join(dir, 'uploads'),
      openAiFallbackModel: 'gpt-4o-mini',
      openAiDefaultCapUsd: 0.006,
      customOpenAiTransport: fakeTransport,
      autoStartWorker: false,
    });
    handles.push(handle);

    // First batch fits inside $0.006 cap (est worst-case for 1 line on gpt-4o-mini < $0.001)
    const okRes = await handle.app.inject({
      method: 'POST',
      url: '/api/ai/openai-fallback/translate',
      payload: {
        sourceLanguage: 'Japanese',
        targetLanguage: 'English',
        lines: [{ id: 'cue_1', sourceText: 'ちょっと待って！', startTimeMs: 1200, endTimeMs: 3100 }],
      },
    });
    expect(okRes.statusCode).toBe(200);
    expect(transportCalls).toBe(1);
    expect(capturedJsonSchemaStrict).toBe(true);
    expect(capturedInputText).toContain('cue_1');

    const okBody = okRes.json() as {
      lines: Array<{ id: string; naturalTranslation: string; startTimeMs?: number; endTimeMs?: number }>;
      spend: { spentUsd: number; capUsd: number; requestCount: number; capReached: boolean };
    };
    // Only original ID is returned with original timestamps preserved
    expect(okBody.lines).toHaveLength(1);
    expect(okBody.lines[0]).toMatchObject({
      id: 'cue_1',
      naturalTranslation: 'Wait a second!',
      startTimeMs: 1200,
      endTimeMs: 3100,
    });
    expect(okBody.spend.spentUsd).toBeCloseTo(0.0045, 5);
    expect(okBody.spend.requestCount).toBe(1);
    expect(okBody.spend.capReached).toBe(false);

    // Lower cap below spentUsd or send a 2-line request whose worst-case cost pushes over $0.005 -> MUST reject BEFORE OpenAI call!
    const capUpdateRes = await handle.app.inject({
      method: 'POST',
      url: '/api/ai/openai-fallback/cap',
      payload: { capUsd: 0.004 },
    });
    expect(capUpdateRes.statusCode).toBe(200);
    expect(capUpdateRes.json().capReached).toBe(true);

    const blockedRes = await handle.app.inject({
      method: 'POST',
      url: '/api/ai/openai-fallback/translate',
      payload: {
        sourceLanguage: 'Japanese',
        targetLanguage: 'English',
        lines: [{ id: 'cue_2', sourceText: '次へ行こう。', startTimeMs: 3500, endTimeMs: 5000 }],
      },
    });
    expect(blockedRes.statusCode).toBe(402);
    expect(blockedRes.json()).toMatchObject({
      code: 'spending_cap_reached',
    });
    // Critical: pre-flight budget check prevented any second call to OpenAI!
    expect(transportCalls).toBe(1);

    // Also verify Responses API text extraction helper and unconfigured provider check
    expect(
      extractResponsesOutputText({
        output: [
          {
            type: 'message',
            content: [{ type: 'output_text', text: '{"lines":[]}' }],
          },
        ],
      }),
    ).toBe('{"lines":[]}');

    const unconfiguredProvider = new OpenAiFallbackTranslationProvider({ apiKey: '' });
    expect(unconfiguredProvider.isConfigured()).toBe(false);
  });
});
