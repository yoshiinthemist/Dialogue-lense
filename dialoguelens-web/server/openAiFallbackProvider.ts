import { z } from 'zod';

export interface OpenAiTranslationInputLine {
  id: string;
  sourceText: string;
  startTimeMs?: number;
  endTimeMs?: number;
}

export interface OpenAiGlossaryItem {
  term: string;
  translation: string;
  note?: string;
}

export interface OpenAiTranslatedLineOutput {
  id: string;
  naturalTranslation: string;
  literalTranslation: string;
  romanization: string;
  culturalNote: string;
}

export interface OpenAiResponsesUsage {
  inputTokens: number;
  outputTokens: number;
}

export interface OpenAiResponsesTransportResult {
  rawJsonText: string;
  usage: OpenAiResponsesUsage;
  modelUsed: string;
}

export interface OpenAiResponsesTransport {
  createStructuredResponse(params: {
    model: string;
    instructions: string;
    inputText: string;
    maxOutputTokens: number;
    jsonSchemaName: string;
    jsonSchema: Record<string, unknown>;
    signal: AbortSignal;
  }): Promise<OpenAiResponsesTransportResult>;
}

export class OpenAiFallbackError extends Error {
  constructor(
    public readonly code:
      | 'CREDENTIALS_UNCONFIGURED'
      | 'TIMEOUT'
      | 'CANCELLED'
      | 'MALFORMED_OUTPUT'
      | 'PROVIDER_FAILED',
    message: string,
  ) {
    super(message);
    this.name = 'OpenAiFallbackError';
  }
}

const OpenAiStructuredLinesSchema = z.object({
  lines: z.array(
    z.object({
      id: z.string().min(1),
      naturalTranslation: z.string(),
      literalTranslation: z.string(),
      romanization: z.string(),
      culturalNote: z.string(),
    }),
  ),
});

interface ModelPricingPerMillion {
  inputUsd: number;
  outputUsd: number;
}

const MODEL_PRICING: Record<string, ModelPricingPerMillion> = {
  'gpt-4o-mini': { inputUsd: 0.15, outputUsd: 0.6 },
  'gpt-4.1-mini': { inputUsd: 0.4, outputUsd: 1.6 },
  'gpt-4.1-nano': { inputUsd: 0.1, outputUsd: 0.4 },
  'gpt-4o': { inputUsd: 2.5, outputUsd: 10.0 },
  'gpt-4.1': { inputUsd: 2.0, outputUsd: 8.0 },
};

const DEFAULT_FALLBACK_PRICING: ModelPricingPerMillion = { inputUsd: 2.5, outputUsd: 10.0 };

export function pricingForModel(model: string): ModelPricingPerMillion {
  const key = model.trim().toLowerCase();
  return MODEL_PRICING[key] ?? DEFAULT_FALLBACK_PRICING;
}

export function calculateCostUsd(model: string, inputTokens: number, outputTokens: number): number {
  const rates = pricingForModel(model);
  const safeIn = Math.max(0, inputTokens);
  const safeOut = Math.max(0, outputTokens);
  return (safeIn / 1_000_000) * rates.inputUsd + (safeOut / 1_000_000) * rates.outputUsd;
}

export const SUBTITLE_TRANSLATION_JSON_SCHEMA: Record<string, unknown> = {
  type: 'object',
  additionalProperties: false,
  required: ['lines'],
  properties: {
    lines: {
      type: 'array',
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['id', 'naturalTranslation', 'literalTranslation', 'romanization', 'culturalNote'],
        properties: {
          id: { type: 'string' },
          naturalTranslation: { type: 'string' },
          literalTranslation: { type: 'string' },
          romanization: { type: 'string' },
          culturalNote: { type: 'string' },
        },
      },
    },
  },
};

export interface OpenAiFallbackProviderOptions {
  apiKey?: string;
  model?: string;
  requestTimeoutMs?: number;
  customTransport?: OpenAiResponsesTransport;
}

/**
 * Authenticated server-side OpenAI Responses API translation provider.
 * Strictly handles unfinished subtitle text translation only; reads OPENAI_API_KEY
 * from server environment and NEVER exposes credentials to clients.
 */
export class OpenAiFallbackTranslationProvider {
  private readonly apiKey: string;
  public readonly model: string;
  private readonly requestTimeoutMs: number;
  private readonly customTransport?: OpenAiResponsesTransport;

  constructor(options: OpenAiFallbackProviderOptions) {
    this.apiKey = options.apiKey?.trim() ?? '';
    this.model = options.model?.trim() || 'gpt-4o-mini';
    this.requestTimeoutMs = options.requestTimeoutMs ?? 25_000;
    this.customTransport = options.customTransport;
  }

  isConfigured(): boolean {
    return Boolean(this.apiKey || this.customTransport);
  }

  buildPromptText(params: {
    lines: OpenAiTranslationInputLine[];
    sourceLanguage: string;
    targetLanguage: string;
    glossary?: OpenAiGlossaryItem[];
    priorContextLines?: Array<{ sourceText: string; translatedText?: string }>;
  }): { instructions: string; inputText: string; maxOutputTokens: number } {
    const instructions = [
      `You are translating unfinished video subtitle lines from ${params.sourceLanguage} into natural ${params.targetLanguage} for spatial speech balloons.`,
      'Rules:',
      '1. Return ONLY valid JSON matching the schema.',
      '2. Preserve every original caption id verbatim. Do NOT merge, split, drop, or reorder lines, and do NOT modify timestamps.',
      '3. Keep naturalTranslation concise, accurate, and natural for subtitles.',
      '4. Provide literalTranslation, romanization (empty string if source already uses Latin script), and optional 1-sentence culturalNote (empty string if none).',
    ].join('\n');

    const sections: string[] = [];
    if (params.glossary && params.glossary.length > 0) {
      sections.push(
        'Series Glossary:\n' +
          params.glossary
            .map((g) => `- ${g.term} => ${g.translation}${g.note ? ` (${g.note})` : ''}`)
            .join('\n'),
      );
    }
    if (params.priorContextLines && params.priorContextLines.length > 0) {
      sections.push(
        'Preceding context lines (context only, do NOT re-emit):\n' +
          params.priorContextLines
            .slice(-4)
            .map((p) => `- ${p.sourceText} -> ${p.translatedText ?? ''}`)
            .join('\n'),
      );
    }
    sections.push(
      'Unfinished subtitle lines to translate:\n' +
        JSON.stringify(
          params.lines.map((l) => ({
            id: l.id,
            sourceText: l.sourceText,
          })),
        ),
    );

    const maxOutputTokens = Math.min(2400, Math.max(320, params.lines.length * 140));
    return {
      instructions,
      inputText: sections.join('\n\n'),
      maxOutputTokens,
    };
  }

  estimateWorstCaseCostUsd(params: {
    lines: OpenAiTranslationInputLine[];
    sourceLanguage: string;
    targetLanguage: string;
    glossary?: OpenAiGlossaryItem[];
    priorContextLines?: Array<{ sourceText: string; translatedText?: string }>;
  }): number {
    const built = this.buildPromptText(params);
    const totalChars = built.instructions.length + built.inputText.length;
    const estInputTokens = Math.ceil(totalChars / 3) + 180;
    return calculateCostUsd(this.model, estInputTokens, built.maxOutputTokens);
  }

  async translateLines(
    params: {
      lines: OpenAiTranslationInputLine[];
      sourceLanguage: string;
      targetLanguage: string;
      glossary?: OpenAiGlossaryItem[];
      priorContextLines?: Array<{ sourceText: string; translatedText?: string }>;
    },
    parentSignal?: AbortSignal,
  ): Promise<{
    lines: OpenAiTranslatedLineOutput[];
    modelUsed: string;
    usage: OpenAiResponsesUsage;
    actualCostUsd: number;
    latencyMs: number;
  }> {
    if (!this.isConfigured()) {
      throw new OpenAiFallbackError(
        'CREDENTIALS_UNCONFIGURED',
        'OPENAI_API_KEY is not configured on the backend server.',
      );
    }
    if (params.lines.length === 0) {
      return {
        lines: [],
        modelUsed: this.model,
        usage: { inputTokens: 0, outputTokens: 0 },
        actualCostUsd: 0,
        latencyMs: 0,
      };
    }
    if (parentSignal?.aborted) {
      throw new OpenAiFallbackError('CANCELLED', 'Request cancelled before OpenAI fallback dispatch.');
    }

    const built = this.buildPromptText(params);
    const combinedController = new AbortController();
    let timedOut = false;

    const onParentAbort = (): void => {
      combinedController.abort(parentSignal?.reason ?? new Error('Parent cancelled'));
    };
    parentSignal?.addEventListener('abort', onParentAbort, { once: true });

    const timeoutHandle = setTimeout(() => {
      timedOut = true;
      combinedController.abort(new Error(`OpenAI fallback timed out after ${this.requestTimeoutMs}ms`));
    }, this.requestTimeoutMs);

    const startedAt = Date.now();
    try {
      const transportResult = this.customTransport
        ? await this.customTransport.createStructuredResponse({
            model: this.model,
            instructions: built.instructions,
            inputText: built.inputText,
            maxOutputTokens: built.maxOutputTokens,
            jsonSchemaName: 'subtitle_translation_batch',
            jsonSchema: SUBTITLE_TRANSLATION_JSON_SCHEMA,
            signal: combinedController.signal,
          })
        : await this.callOfficialResponsesApi({
            model: this.model,
            instructions: built.instructions,
            inputText: built.inputText,
            maxOutputTokens: built.maxOutputTokens,
            signal: combinedController.signal,
          });

      let parsedJson: unknown;
      try {
        parsedJson = JSON.parse(transportResult.rawJsonText);
      } catch {
        throw new OpenAiFallbackError('MALFORMED_OUTPUT', 'OpenAI Responses API returned non-JSON output.');
      }

      const validated = OpenAiStructuredLinesSchema.safeParse(parsedJson);
      if (!validated.success) {
        throw new OpenAiFallbackError(
          'MALFORMED_OUTPUT',
          `OpenAI output failed schema validation: ${validated.error.issues[0]?.message ?? 'invalid schema'}`,
        );
      }

      const expectedIds = new Set(params.lines.map((l) => l.id));
      const matchedLines = validated.data.lines.filter((line) => expectedIds.has(line.id));
      const actualCostUsd = calculateCostUsd(
        transportResult.modelUsed,
        transportResult.usage.inputTokens,
        transportResult.usage.outputTokens,
      );

      return {
        lines: matchedLines,
        modelUsed: transportResult.modelUsed,
        usage: transportResult.usage,
        actualCostUsd,
        latencyMs: Date.now() - startedAt,
      };
    } catch (err) {
      if (err instanceof OpenAiFallbackError) throw err;
      if (parentSignal?.aborted) {
        throw new OpenAiFallbackError('CANCELLED', 'OpenAI fallback request was cancelled.');
      }
      if (timedOut) {
        throw new OpenAiFallbackError('TIMEOUT', `OpenAI fallback timed out after ${this.requestTimeoutMs}ms.`);
      }
      const msg = err instanceof Error ? err.message : String(err);
      throw new OpenAiFallbackError('PROVIDER_FAILED', `OpenAI Responses API failed: ${msg}`);
    } finally {
      clearTimeout(timeoutHandle);
      parentSignal?.removeEventListener('abort', onParentAbort);
    }
  }

  private async callOfficialResponsesApi(params: {
    model: string;
    instructions: string;
    inputText: string;
    maxOutputTokens: number;
    signal: AbortSignal;
  }): Promise<OpenAiResponsesTransportResult> {
    const response = await fetch('https://api.openai.com/v1/responses', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${this.apiKey}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({
        model: params.model,
        instructions: params.instructions,
        input: params.inputText,
        max_output_tokens: params.maxOutputTokens,
        temperature: 0.2,
        store: false,
        text: {
          format: {
            type: 'json_schema',
            name: 'subtitle_translation_batch',
            strict: true,
            schema: SUBTITLE_TRANSLATION_JSON_SCHEMA,
          },
        },
      }),
      signal: params.signal,
    });

    const rawBody = await response.text();
    if (!response.ok) {
      throw new OpenAiFallbackError(
        'PROVIDER_FAILED',
        `HTTP ${response.status} from OpenAI Responses API: ${rawBody.slice(0, 240)}`,
      );
    }

    let payload: OpenAiApiResponsePayload;
    try {
      payload = JSON.parse(rawBody) as OpenAiApiResponsePayload;
    } catch {
      throw new OpenAiFallbackError('MALFORMED_OUTPUT', 'Invalid JSON envelope from OpenAI Responses API.');
    }

    const extractedText = extractResponsesOutputText(payload);
    if (!extractedText) {
      throw new OpenAiFallbackError('MALFORMED_OUTPUT', 'OpenAI Responses API returned empty output text.');
    }

    const inputTokens = Number(payload.usage?.input_tokens ?? 0);
    const outputTokens = Number(payload.usage?.output_tokens ?? 0);
    return {
      rawJsonText: extractedText,
      usage: {
        inputTokens: Number.isFinite(inputTokens) ? inputTokens : 0,
        outputTokens: Number.isFinite(outputTokens) ? outputTokens : 0,
      },
      modelUsed: typeof payload.model === 'string' && payload.model ? payload.model : params.model,
    };
  }
}

interface OpenAiApiContentPart {
  type?: string;
  text?: string;
}

interface OpenAiApiOutputItem {
  type?: string;
  content?: OpenAiApiContentPart[];
}

interface OpenAiApiResponsePayload {
  model?: string;
  output_text?: string;
  output?: OpenAiApiOutputItem[];
  usage?: {
    input_tokens?: number;
    output_tokens?: number;
  };
}

export function extractResponsesOutputText(payload: OpenAiApiResponsePayload): string {
  if (typeof payload.output_text === 'string' && payload.output_text.trim().length > 0) {
    return payload.output_text.trim();
  }
  if (!Array.isArray(payload.output)) return '';
  const chunks: string[] = [];
  for (const item of payload.output) {
    if (!Array.isArray(item.content)) continue;
    for (const part of item.content) {
      if (typeof part.text === 'string' && part.text.trim().length > 0) {
        chunks.push(part.text.trim());
      }
    }
  }
  return chunks.join('\n').trim();
}
