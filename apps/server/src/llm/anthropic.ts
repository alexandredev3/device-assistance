import Anthropic from "@anthropic-ai/sdk";
import type { CreateProvider, ToolResult, Usage } from "./contract.ts";
import { checkEffort } from "./effort.ts";

export const anthropic: CreateProvider = ({ model = "claude-sonnet-5-6", effort = "low", apiKey }) => {
  if (!apiKey) throw new Error("The anthropic provider needs AJUDA_API_KEY");
  const level = checkEffort(effort, ["low", "medium", "high", "xhigh", "max"]);
  const client = new Anthropic({ apiKey });

  return {
    model,
    async run({ system, message, tools, callTool, signal }) {
      const usage: Usage = { inputTokens: 0, cachedInputTokens: 0, outputTokens: 0 };
      const messages: Anthropic.MessageParam[] = [{ role: "user", content: message }];

      while (true) {
        const reply = await client.messages.create(
          {
            model,
            max_tokens: 16_000,
            output_config: { effort: level },
            // Two caches: tools and system prompt for the next task, the whole conversation for the next turn.
            system: [{ type: "text", text: system, cache_control: { type: "ephemeral" } }],
            cache_control: { type: "ephemeral" },
            tools: tools.map((t) => ({ name: t.name, description: t.description, input_schema: t.inputSchema })),
            tool_choice: { type: "auto", disable_parallel_tool_use: true },
            messages,
          },
          { signal },
        );
        const cached = reply.usage.cache_read_input_tokens ?? 0;
        usage.inputTokens += reply.usage.input_tokens + (reply.usage.cache_creation_input_tokens ?? 0) + cached;
        usage.cachedInputTokens += cached;
        usage.outputTokens += reply.usage.output_tokens;

        if (reply.stop_reason === "end_turn") return usage;
        // Any other stop, such as max_tokens or refusal, can leave half a tool call that must not run.
        if (reply.stop_reason !== "tool_use") throw new Error(`The model stopped early: ${reply.stop_reason}`);

        const results: Anthropic.ToolResultBlockParam[] = [];
        for (const block of reply.content) {
          if (block.type !== "tool_use") continue;
          const result = await callTool(block.name, block.input as Record<string, unknown>);
          if (result.isOver) return usage;
          results.push({ type: "tool_result", tool_use_id: block.id, content: content(result) });
        }
        // The reply goes back unchanged, because the API checks the thinking in it.
        messages.push({ role: "assistant", content: reply.content }, { role: "user", content: results });
      }
    },
  };
};

function content({ text, imageBase64 }: ToolResult): Anthropic.ToolResultBlockParam["content"] {
  if (!imageBase64) return text;
  return [
    { type: "text", text },
    { type: "image", source: { type: "base64", media_type: "image/jpeg", data: imageBase64 } },
  ];
}
