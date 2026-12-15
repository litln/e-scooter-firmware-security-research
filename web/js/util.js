/** Simple async FIFO queue: push() from an event handler, shift() awaits the next item (or
 *  null on timeout). JS's equivalent of Kotlin's Channel used in NinebotSession.kt. */
export class AsyncQueue {
  constructor() {
    this.items = [];
    this.waiters = [];
  }

  push(item) {
    if (this.waiters.length > 0) {
      this.waiters.shift()(item);
    } else {
      this.items.push(item);
    }
  }

  /** Resolves with the next item, or null if none arrives within `timeoutMs`. */
  shift(timeoutMs) {
    if (this.items.length > 0) return Promise.resolve(this.items.shift());
    return new Promise((resolve) => {
      let done = false;
      const timer = setTimeout(() => {
        if (done) return;
        done = true;
        const idx = this.waiters.indexOf(settle);
        if (idx >= 0) this.waiters.splice(idx, 1);
        resolve(null);
      }, timeoutMs);
      const settle = (item) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve(item);
      };
      this.waiters.push(settle);
    });
  }
}

export function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export function hex(bytes) {
  return Array.from(bytes).map((b) => b.toString(16).padStart(2, '0').toUpperCase()).join(' ');
}
