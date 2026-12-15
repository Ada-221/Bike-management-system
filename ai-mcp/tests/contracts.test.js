import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { proposalSchema, toolSchemas, validate } from "../src/contract.js";

const json = async file => JSON.parse(await readFile(new URL("../../contracts/ai-mcp/v1/" + file, import.meta.url)));

test("v1 call, protocol and proposal examples satisfy their schemas", async () => {
  for (const [name, schema] of toolSchemas) {
    const call = await json("examples/" + name.replaceAll("_", "-") + ".call.json");
    assert.deepEqual(validate(call, schema.input), [], name);
  }
  const { request, response } = await json("examples/mcp-tool-call-result.json");
  const { name, arguments: args } = request.body.params;
  assert.equal(response.id, request.body.id);
  assert.deepEqual(validate(args, toolSchemas.get(name).input), []);
  assert.deepEqual(validate(response.result.structuredContent, toolSchemas.get(name).output), []);
  assert.deepEqual(JSON.parse(response.result.content[0].text), response.result.structuredContent);
  assert.deepEqual(validate(await json("examples/ai-proposal.pending.json"), proposalSchema), []);
});

test("v1 rejects every invalid fixture against its declared schema", async () => {
  const dir = "fixtures/invalid/";
  const { fixtures } = await json(dir + "manifest.json");
  assert.ok(fixtures.length);
  for (const { file, schema, reason } of fixtures) {
    assert.ok(validate(await json(dir + file), await json(dir + schema)).length, reason);
  }
});
