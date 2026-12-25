import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { TOOLS } from "../src/tools.ts";

test("the phone app implements every tool", () => {
  const app = readFileSync(join(import.meta.dirname, "../../android/app/src/main/java/app/ajuda/Assistant.kt"), "utf8");
  const implemented = [...app.matchAll(/action\.tool == "(\w+)"|^\s*"(\w+)" ->/gm)].map((m) => m[1] ?? m[2]);
  assert.deepEqual(
    TOOLS.map((t) => t.name).filter((name) => !implemented.includes(name)),
    [],
  );
});
