#!/usr/bin/env node
import { writeFileSync } from "node:fs";
import { text } from "node:stream/consumers";

const option = (name: string) => process.argv[process.argv.indexOf(name) + 1];
const report = (is_error: boolean) =>
  console.log(
    JSON.stringify({
      is_error,
      usage: { input_tokens: 10, cache_creation_input_tokens: 20, cache_read_input_tokens: 70, output_tokens: 5 },
      total_cost_usd: 0.01,
    }),
  );
process.on("SIGINT", () => {
  report(true);
  process.exit(0);
});

const message = await text(process.stdin);
if (process.env.FAKE_CALLS === "hang") await new Promise((r) => setTimeout(r, 60_000));
if (process.env.FAKE_CALLS === "fail") {
  console.error("not signed in");
  process.exit(1);
}

const { mcpServers } = JSON.parse(option("--mcp-config")) as { mcpServers: { phone: { url: string } } };
let id = 0;
async function rpc<Result>(method: string, params?: object) {
  const res = await fetch(mcpServers.phone.url, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ jsonrpc: "2.0", id: ++id, method, params }),
  });
  const body = await res.text();
  const reply = JSON.parse(body.includes("data: ") ? body.split("data: ")[1] : body) as { result: Result };
  return reply.result;
}

await rpc("initialize", { protocolVersion: "2025-06-18" });
const { tools } = await rpc<{ tools: object[] }>("tools/list");
const results: { text?: string; image?: string }[] = [];
for (const [name, args] of JSON.parse(process.env.FAKE_CALLS ?? "[]") as [string, object][]) {
  const { content } = await rpc<{ content: { text?: string; data?: string }[] }>("tools/call", {
    name,
    arguments: args,
  });
  results.push({ text: content[0].text, image: content[1]?.data });
}
const { tool_choice } = JSON.parse(process.env.CLAUDE_CODE_EXTRA_BODY ?? "{}") as {
  tool_choice?: { disable_parallel_tool_use: boolean };
};
writeFileSync(
  process.env.FAKE_SEEN_FILE ?? "",
  JSON.stringify({
    system: option("--system-prompt"),
    message,
    tools,
    oneToolPerTurn: tool_choice?.disable_parallel_tool_use,
    results,
  }),
);
report(false);
