import test from "node:test";
import assert from "node:assert/strict";
import { merge, moveCursor } from "../../main/resources/public/merge.js";

test("keeps both changes when they are in different places", () => {
  assert.equal(merge("one two three", "ONE two three", "one two THREE"), "ONE two THREE");
  assert.equal(merge("one two three", "one two THREE", "ONE two three"), "ONE two THREE");
});

test("keeps both texts when two people type in the same place", () => {
  assert.equal(merge("ab", "aXb", "aYb"), "aYXb");
});

test("one person deletes around what the other one typed", () => {
  assert.equal(merge("hello world", "hello", "hello big world"), "hellobig ");
});

test("does nothing extra when only one side changed", () => {
  assert.equal(merge("a", "a", "b"), "b");
  assert.equal(merge("a", "b", "a"), "b");
  assert.equal(merge("a", "b", "b"), "b");
});

test("the cursor stays next to the same text", () => {
  assert.equal(moveCursor(5, "hello", "say hello"), 9);
  assert.equal(moveCursor(2, "hello", "hello there"), 2);
});
