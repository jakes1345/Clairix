// The phone's side of blind tokens (src/tokens.ts): @noble/curves' RFC 9497
// VOPRF, an implementation independent of the relay's Rust one.
import assert from "node:assert/strict";
import { ristretto255_oprf as S } from "@noble/curves/ed25519.js";

export const b64url = (bytes) => Buffer.from(bytes).toString("base64url");
export const fromB64url = (s) => new Uint8Array(Buffer.from(s, "base64url"));

/** Asks for [n] blind tokens of [kind] and finalizes them the way the app does, checking the proof against GET /. */
export async function blindTokens(relay, phone, n, kind = "delivery") {
  const keys = (await relay.call("GET", "/")).json.tokens;
  const inputs = Array.from({ length: n }, () => crypto.getRandomValues(new Uint8Array(32)));
  const blinds = inputs.map((i) => S.voprf.blind(i));
  const res = await phone.signed("POST", "/v1/tokens", { kind, blinded: blinds.map((b) => b64url(b.blinded)) });
  if (res.status !== 200) return { res, tokens: [] };
  assert.equal(res.json.key, keys.keys[kind], "issued under the key GET / publishes");
  assert.equal(res.json.epoch, keys.epoch);
  const granted = res.json.evaluated.length;
  const outputs = S.voprf.finalizeBatch(
    inputs.slice(0, granted).map((input, i) => ({ input, blind: blinds[i].blind, blinded: blinds[i].blinded, evaluated: fromB64url(res.json.evaluated[i]) })),
    fromB64url(keys.keys[kind]),
    fromB64url(res.json.proof),
  );
  const tokens = outputs.map((o, i) => `2.${res.json.epoch}.${b64url(inputs[i])}.${b64url(o)}`);
  return { res, tokens, inputs, outputs };
}
