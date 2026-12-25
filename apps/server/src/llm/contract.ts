export interface LlmProvider {
  readonly model: string;
  run(conversation: Conversation): Promise<Usage>;
}

export interface Conversation {
  system: string;
  message: string;
  tools: Tool[];
  callTool: (name: string, input: Record<string, unknown>) => Promise<ToolResult>;
  signal: AbortSignal;
}

export interface Tool {
  name: string;
  description: string;
  inputSchema: { type: "object"; properties: Record<string, unknown>; required: string[]; additionalProperties: false };
}

export interface ToolResult {
  text: string;
  imageBase64?: string;
  isOver: boolean;
}

export interface Usage {
  inputTokens: number;
  cachedInputTokens: number;
  outputTokens: number;
  costUsd?: number;
}

export interface ProviderConfig {
  model?: string;
  effort?: string;
  apiKey?: string;
}

export type CreateProvider = (config: ProviderConfig) => LlmProvider;
