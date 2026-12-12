// Pairing-screen rules, kept apart from the page so they can be tested (test/pairing.test.mjs).
//
// A pairing code may reach someone else too (a screenshot, a QR scanner or clipboard app). Anyone
// holding it can announce a phone identity in answer, so two different identities answering one
// code mean it cannot be trusted: neither may be confirmed, and the one on screen must never be
// swapped for another under the user's eyes.

/** Answers seen for one pairing code. */
export function newPairing() {
  return { first: null, conflict: false };
}

/**
 * A phone answered the current code with identity [who] (its public keys, as one string). Returns
 * "show" for the first identity, "same" when it repeats itself (the phone announces every minute),
 * and "conflict" once a different identity has answered: from then on, for this code, always.
 */
export function onAnswer(state, who) {
  if (state.conflict) return "conflict";
  if (state.first === null) {
    state.first = who;
    return "show";
  }
  if (who === state.first) return "same";
  state.conflict = true;
  return "conflict";
}
