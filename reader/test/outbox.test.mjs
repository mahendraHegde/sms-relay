import { test } from "node:test";
import assert from "node:assert/strict";
import { PER_HELLO, forHello, sendNow } from "../outbox.js";

const DAY = 86_400_000;
const at = (ts, sentAt) => ({ payload: { cmd: `c${ts}`, ts }, ...(sentAt ? { sentAt } : {}) });

test("a hello carries the oldest commands first, at most PER_HELLO of them", () => {
  assert.ok(PER_HELLO < 32, "the phone queues at most 32 commands");
  const pending = [];
  for (let i = 40; i > 0; i--) pending.push(at(i * 1000)); // newest first, as storage may return them
  const { expire, send } = forHello(pending, 50_000, 7 * DAY);
  assert.equal(expire.length, 0);
  assert.equal(send.length, PER_HELLO);
  assert.deepEqual(send.map((c) => c.payload.ts), Array.from({ length: PER_HELLO }, (_, i) => (i + 1) * 1000));
});

test("every command too old for the phone expires, whatever the cap", () => {
  const now = 100 * DAY;
  const pending = [];
  for (let i = 0; i < 30; i++) pending.push(at(now - 8 * DAY + i)); // too old
  pending.push(at(now - 1000));
  const { expire, send } = forHello(pending, now, 6.5 * DAY);
  assert.equal(expire.length, 30);
  assert.deepEqual(send.map((c) => c.payload.ts), [now - 1000]);
});

test("a new command goes out at once only when nothing older still waits", () => {
  const sent = [at(1, 5), at(2, 5)];
  const c = at(3);
  assert.equal(sendNow([...sent, c], c), true);
  const unsentOlder = [at(1, 5), at(2)]; // left over from a bulk delete, not sent yet
  assert.equal(sendNow([...unsentOlder, c], c), false);
  const many = Array.from({ length: PER_HELLO }, (_, i) => at(i, 5));
  assert.equal(sendNow([...many, c], c), false); // more than PER_HELLO waiting
});
