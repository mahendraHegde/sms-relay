import { test } from "node:test";
import assert from "node:assert/strict";
import { newPairing, onAnswer } from "../pairing.js";

test("the first identity is shown, and repeating itself changes nothing", () => {
  const p = newPairing();
  assert.equal(onAnswer(p, "phone"), "show");
  assert.equal(onAnswer(p, "phone"), "same");
  assert.equal(onAnswer(p, "phone"), "same");
});

test("a second, different identity makes the code untrustworthy for good", () => {
  for (const order of [["phone", "other"], ["other", "phone"]]) {
    const p = newPairing();
    assert.equal(onAnswer(p, order[0]), "show");
    assert.equal(onAnswer(p, order[1]), "conflict");
    // Neither the first nor the second may be confirmed afterwards, whoever repeats.
    assert.equal(onAnswer(p, order[0]), "conflict");
    assert.equal(onAnswer(p, order[1]), "conflict");
  }
});

test("a new code starts with a clean slate", () => {
  const p = newPairing();
  onAnswer(p, "phone");
  onAnswer(p, "other");
  const q = newPairing();
  assert.equal(onAnswer(q, "other"), "show");
});
