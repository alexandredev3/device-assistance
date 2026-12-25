import { anthropic } from "./anthropic.ts";
import { claudeCode } from "./claudeCode.ts";
import type { CreateProvider, LlmProvider } from "./contract.ts";

export const PROVIDERS: Record<string, CreateProvider> = {
  "claude-code": claudeCode,
  anthropic,
};

export function providerFromEnv(env: NodeJS.ProcessEnv): LlmProvider {
  const name = env.AJUDA_PROVIDER;
  if (!name || !Object.hasOwn(PROVIDERS, name)) {
    throw new Error(`Set AJUDA_PROVIDER to one of: ${Object.keys(PROVIDERS).join(", ")}`);
  }
  return PROVIDERS[name]({ model: env.AJUDA_MODEL, effort: env.AJUDA_EFFORT, apiKey: env.AJUDA_API_KEY });
}
