// When the reader's pending commands go out, kept apart from the page so it can be tested
// (test/outbox.test.mjs). A pending command is { payload: { cmd, ts, ... }, sentAt? }.

// Commands sent per hello: the phone queues at most 32 at a time and drops the rest (they come
// again with a later hello), and over 600 publishes a minute make it drop the connection.
export const PER_HELLO = 25;

/**
 * With a hello: every command too old for the phone to accept is expired, and the oldest PER_HELLO
 * of the rest are sent, in the order the user made them.
 */
export function forHello(pending, now, expireMs) {
  const expire = [];
  const send = [];
  for (const c of [...pending].sort((a, b) => a.payload.ts - b.payload.ts)) {
    if (now - c.payload.ts > expireMs) expire.push(c);
    else if (send.length < PER_HELLO) send.push(c);
  }
  return { expire, send };
}

/**
 * A command just made goes out at once only while few wait and every older one has gone out at
 * least once; otherwise it waits its turn with the next hello (a newer rule set or approval must not
 * overtake an older one still waiting).
 */
export function sendNow(pending, c) {
  return pending.length <= PER_HELLO && pending.every((o) => o === c || o.sentAt);
}
