// Merging two people's changes to the same text. No page code here, so it can be tested on its own.

/** The one stretch of text that differs: base[start..end) was replaced by `text`. */
export function diff(base, changed) {
  let start = 0;
  const shortest = Math.min(base.length, changed.length);
  while (start < shortest && base[start] === changed[start]) start++;
  let tail = 0;
  while (tail < shortest - start && base[base.length - 1 - tail] === changed[changed.length - 1 - tail]) tail++;
  return { start, end: base.length - tail, text: changed.slice(start, changed.length - tail) };
}

/**
 * Both `mine` and `theirs` started from `base`. Returns text with both changes in it.
 * If they touch the same place, both new pieces of text are kept, theirs first.
 */
export function merge(base, mine, theirs) {
  if (mine === base) return theirs;
  if (theirs === base || mine === theirs) return mine;
  const a = diff(base, mine);
  const b = diff(base, theirs);
  const apply = (parts) => {
    let result = "";
    let at = 0;
    for (const p of parts) {
      result += base.slice(at, p.start) + p.text;
      at = p.end;
    }
    return result + base.slice(at);
  };
  if (b.end <= a.start) return apply([b, a]);
  if (a.end <= b.start) return apply([a, b]);
  return apply([{ start: Math.min(a.start, b.start), end: Math.max(a.end, b.end), text: b.text + a.text }]);
}

/** Where the cursor should go after `before` turned into `after`. */
export function moveCursor(position, before, after) {
  const change = diff(before, after);
  if (position <= change.start) return position;
  if (position >= change.end) return position + after.length - before.length;
  return change.start + change.text.length;
}
