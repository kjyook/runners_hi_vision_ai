import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { createHash } from "node:crypto";
import fs, { chmod, lstat, mkdir, mkdtemp, open, readFile, readdir, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { EvidenceBlobError, FileEvidenceBlobStore } from "../dist/evidence/file-store.js";

// Tiny 1x1 image fixtures, not student photographs. PNG/JPEG were encoded locally;
// the tests exercise container checks and never assert full pixel decoding.
const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4//8/AAX+Av4N70a4AAAAAElFTkSuQmCC", "base64");
const jpeg = Buffer.from("/9j/wAARCAABAAEDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9sAQwACAgICAgIDAgIDBQMDAwUGBQUFBQYIBgYGBgYICggICAgICAoKCgoKCgoKDAwMDAwMDg4ODg4PDw8PDw8PDw8P/9sAQwECAgIEBAQHBAQHEAsJCxAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ/90ABAAB/9oADAMBAAIRAxEAPwD9/KKKKAP/2Q==", "base64");
const webp = Buffer.from("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA", "base64");
const key = "a".repeat(64);
const otherKey = "b".repeat(64);

function descriptor(bytes = png, mimeType = "image/png", storageKey = key) {
  return { storageKey, contentHash: createHash("sha256").update(bytes).digest("hex"), byteSize: bytes.byteLength, mimeType };
}

async function fixture(t, maximum = 4096) {
  const parent = await mkdtemp(join(tmpdir(), "evidence-store-test-"));
  t.after(() => rm(parent, { recursive: true, force: true }));
  const directory = join(parent, "private");
  const store = new FileEvidenceBlobStore({ directory, maxBytesPerFile: maximum });
  return { parent, directory, store, file: (storageKey = key) => join(directory, `${storageKey}.blob`) };
}

function errorCode(code) {
  return (error) => {
    assert.ok(error instanceof EvidenceBlobError);
    assert.equal(error.code, code);
    assert.equal(error.message, `Evidence blob operation failed: ${code}`);
    assert.equal(error.cause, undefined);
    assert.equal(error.path, undefined);
    return true;
  };
}

for (const [name, bytes, mime] of [["PNG", png, "image/png"], ["JPEG", jpeg, "image/jpeg"], ["WebP", webp, "image/webp"]]) {
  test(`${name} is privately persisted, verified and survives a new adapter instance`, async (t) => {
    const { store, directory, file } = await fixture(t);
    const input = descriptor(bytes, mime);
    assert.deepEqual(await store.put(input, bytes), { status: "stored" });
    assert.equal((await lstat(directory)).mode & 0o7777, 0o700);
    assert.equal((await lstat(file())).mode & 0o7777, 0o600);
    assert.deepEqual(await readdir(directory), [`${key}.blob`]);
    const reopened = new FileEvidenceBlobStore({ directory, maxBytesPerFile: 4096 });
    assert.deepEqual(await reopened.read(input), new Uint8Array(bytes));
    assert.deepEqual(await reopened.put(input, bytes), { status: "reused" });
  });
}

test("one-byte async chunks are accepted and empty chunks do not break the envelope", async (t) => {
  const { store } = await fixture(t, png.byteLength);
  async function* chunks() {
    for (const byte of png) {
      yield Uint8Array.of(byte);
      yield new Uint8Array(0);
    }
  }
  assert.deepEqual(await store.put(descriptor(), chunks()), { status: "stored" });
  assert.deepEqual(await store.read(descriptor()), new Uint8Array(png));
});

test("cross-instance concurrent duplicate requests create one immutable asset", async (t) => {
  const { store, directory, file } = await fixture(t);
  const second = new FileEvidenceBlobStore({ directory, maxBytesPerFile: 4096 });
  const input = descriptor();
  const results = await Promise.all(Array.from({ length: 12 }, (_, index) => (index % 2 ? second : store).put(input, png)));
  assert.equal(results.filter((result) => result.status === "stored").length, 1);
  assert.equal(results.filter((result) => result.status === "reused").length, 11);
  assert.deepEqual(await readdir(directory), [`${key}.blob`]);
  assert.equal((await lstat(file())).nlink, 1);
  const before = await lstat(file());
  assert.deepEqual(await store.put(input, png), { status: "reused" });
  assert.equal((await lstat(file())).ino, before.ino);
});

test("valid different content at an occupied key cannot overwrite the original", async (t) => {
  const { store, directory, file } = await fixture(t);
  await store.put(descriptor(), png);
  await assert.rejects(store.put(descriptor(jpeg, "image/jpeg"), jpeg), errorCode("corrupt_existing"));
  assert.deepEqual(await readFile(file()), png);
  assert.deepEqual(await readdir(directory), [`${key}.blob`]);
});

test("returned bytes are detached from stored bytes and other read results", async (t) => {
  const { store } = await fixture(t);
  await store.put(descriptor(), png);
  const first = await store.read(descriptor());
  const second = await store.read(descriptor());
  first.fill(0);
  assert.deepEqual(second, new Uint8Array(png));
  assert.deepEqual(await store.read(descriptor()), new Uint8Array(png));
});

test("direct body and descriptor are captured before asynchronous work", async (t) => {
  const { store } = await fixture(t);
  const input = descriptor();
  const body = Uint8Array.from(png);
  const pending = store.put(input, body);
  body.fill(0);
  input.storageKey = otherKey;
  input.contentHash = "0".repeat(64);
  input.mimeType = "image/jpeg";
  input.byteSize = 1;
  assert.deepEqual(await pending, { status: "stored" });
  assert.deepEqual(await store.read(descriptor()), new Uint8Array(png));
  assert.equal(await store.read(descriptor(png, "image/png", otherKey)), null);
});

test("only exact lowercase server keys are accepted; unknown valid keys return null", async (t) => {
  const { store, parent } = await fixture(t);
  const outside = join(parent, "outside");
  await writeFile(outside, "untouched");
  for (const badKey of ["../outside", "/tmp/outside", "a".repeat(63), "a".repeat(65), "A".repeat(64), `${key}/..`, "", null, 10]) {
    await assert.rejects(store.put({ ...descriptor(), storageKey: badKey }, png), errorCode("invalid_storage_key"));
    await assert.rejects(store.read({ ...descriptor(), storageKey: badKey }), errorCode("invalid_storage_key"));
    await assert.rejects(store.remove(badKey), errorCode("invalid_storage_key"));
  }
  assert.equal(await store.read(descriptor()), null);
  await store.remove(key);
  assert.equal(await readFile(outside, "utf8"), "untouched");
});

test("malformed, unsafe, zero and over-limit descriptors fail before writing", async (t) => {
  const { store, parent } = await fixture(t, png.byteLength);
  for (const change of [
    { contentHash: "xyz" }, { contentHash: "F".repeat(64) }, { contentHash: null },
    { byteSize: 0 }, { byteSize: -1 }, { byteSize: 1.5 }, { byteSize: Number.NaN },
    { byteSize: Number.MAX_SAFE_INTEGER + 1 }, { byteSize: png.byteLength + 1 },
    { mimeType: "image/svg+xml" }, { mimeType: null },
  ]) {
    await assert.rejects(store.put({ ...descriptor(), ...change }, png), errorCode("invalid_descriptor"));
    await assert.rejects(store.read({ ...descriptor(), ...change }), errorCode("invalid_descriptor"));
  }
  await assert.rejects(store.put(null, png), errorCode("invalid_descriptor"));
  assert.deepEqual(await readdir(parent), []);
});

test("wrong declared size and actual hash are rejected without an acknowledged file", async (t) => {
  const { store, directory } = await fixture(t);
  await assert.rejects(store.put(descriptor(), png.subarray(1)), errorCode("size_mismatch"));
  await assert.rejects(store.put({ ...descriptor(), contentHash: "0".repeat(64) }, png), errorCode("hash_mismatch"));
  assert.deepEqual(await readdir(directory), []);
});

test("MIME mismatch and malformed container envelopes fail even with a matching hash", async (t) => {
  const { store, directory } = await fixture(t);
  await assert.rejects(store.put(descriptor(png, "image/jpeg"), png), errorCode("mime_mismatch"));
  const malformedPng = Buffer.from(png);
  malformedPng[malformedPng.length - 1] ^= 1;
  const malformedWebp = Buffer.from(webp);
  malformedWebp.writeUInt32LE(0, 4);
  const malformedJpeg = jpeg.subarray(0, jpeg.length - 2);
  for (const [bytes, mime] of [[malformedPng, "image/png"], [malformedWebp, "image/webp"], [malformedJpeg, "image/jpeg"], [Buffer.from("<svg/>"), "image/png"]]) {
    await assert.rejects(store.put(descriptor(bytes, mime), bytes), errorCode("mime_mismatch"));
  }
  assert.deepEqual(await readdir(directory), []);
});

test("short/oversized streams stop and clean only their own temporary files", async (t) => {
  const { store, directory } = await fixture(t);
  await store.init();
  const foreign = join(directory, ".tmp-owned-by-another-request");
  await writeFile(foreign, "keep");
  async function* short() { yield png.subarray(0, 20); }
  async function* oversized() { yield png; yield Uint8Array.of(1); }
  async function* hugeChunk() { yield new Uint8Array(5000); }
  for (const body of [short(), oversized(), hugeChunk()]) {
    await assert.rejects(store.put(descriptor(), body), errorCode("size_mismatch"));
  }
  assert.deepEqual(await readdir(directory), [".tmp-owned-by-another-request"]);
  assert.equal(await readFile(foreign, "utf8"), "keep");
});

test("bad body/chunks and throwing input streams produce sanitized errors and can retry", async (t) => {
  const { store, directory } = await fixture(t);
  for (const body of [null, "image", [png], { [Symbol.asyncIterator]: 1 }]) {
    await assert.rejects(store.put(descriptor(), body), errorCode("invalid_body"));
  }
  async function* invalidChunk() { yield png.subarray(0, 5); yield "secret path"; }
  async function* failedStream() { yield png.subarray(0, 5); throw new Error("secret /student/local/folder"); }
  await assert.rejects(store.put(descriptor(), invalidChunk()), errorCode("invalid_body"));
  await assert.rejects(store.put(descriptor(), failedStream()), errorCode("storage_failure"));
  assert.deepEqual(await readdir(directory), []);
  assert.deepEqual(await store.put(descriptor(), png), { status: "stored" });
});

test("corruption is detected by reads and retries and is never silently repaired", async (t) => {
  const { store, file, directory } = await fixture(t);
  await store.put(descriptor(), png);
  const corrupted = Buffer.from(png);
  corrupted[40] ^= 1;
  await writeFile(file(), corrupted);
  await assert.rejects(store.read(descriptor()), errorCode("corrupt_existing"));
  await assert.rejects(store.put(descriptor(), png), errorCode("corrupt_existing"));
  assert.deepEqual(await readFile(file()), corrupted);
  assert.deepEqual(await readdir(directory), [`${key}.blob`]);
});

test("existing descriptor size or MIME mismatch, truncation and public permissions fail closed", async (t) => {
  const { store, file } = await fixture(t);
  await store.put(descriptor(), png);
  await assert.rejects(store.read({ ...descriptor(), byteSize: png.byteLength - 1 }), errorCode("corrupt_existing"));
  await assert.rejects(store.read({ ...descriptor(), mimeType: "image/webp" }), errorCode("corrupt_existing"));
  await writeFile(file(), png.subarray(0, 20));
  await assert.rejects(store.read(descriptor()), errorCode("corrupt_existing"));
  await writeFile(file(), png);
  await chmod(file(), 0o644);
  await assert.rejects(store.read(descriptor()), errorCode("corrupt_existing"));
  await assert.rejects(store.put(descriptor(), png), errorCode("corrupt_existing"));
});

test("leaf symlinks cannot be read, overwritten or followed by deletion", async (t) => {
  const { store, parent, file, directory } = await fixture(t);
  await store.init();
  const outside = join(parent, "student-original.png");
  await writeFile(outside, png, { mode: 0o600 });
  await symlink(outside, file());
  await assert.rejects(store.read(descriptor()), errorCode("corrupt_existing"));
  await assert.rejects(store.put(descriptor(), png), errorCode("corrupt_existing"));
  await assert.rejects(store.remove(key), errorCode("corrupt_existing"));
  assert.equal((await lstat(file())).isSymbolicLink(), true);
  assert.deepEqual(await readFile(outside), png);
  assert.deepEqual(await readdir(directory), [`${key}.blob`]);
});

test("existing directories at blob keys are neither traversed nor removed", async (t) => {
  const { store, file, directory } = await fixture(t);
  await store.init();
  await mkdir(file());
  await writeFile(join(file(), "unrelated"), "keep");
  await assert.rejects(store.read(descriptor()), errorCode("corrupt_existing"));
  await assert.rejects(store.put(descriptor(), png), errorCode("corrupt_existing"));
  await assert.rejects(store.remove(key), errorCode("corrupt_existing"));
  assert.equal(await readFile(join(file(), "unrelated"), "utf8"), "keep");
  assert.deepEqual(await readdir(directory), [`${key}.blob`]);
});

test("remove deletes exactly the selected blob and tolerates a repeated delete", async (t) => {
  const { store, directory } = await fixture(t);
  await store.put(descriptor(), png);
  await store.put(descriptor(png, "image/png", otherKey), png);
  await store.remove(key);
  assert.equal(await store.read(descriptor()), null);
  await store.remove(key);
  assert.deepEqual(await readdir(directory), [`${otherKey}.blob`]);
  assert.deepEqual(await store.read(descriptor(png, "image/png", otherKey)), new Uint8Array(png));
});

test("symlink, non-directory, missing-parent and public root failures reveal no paths", async (t) => {
  const { parent } = await fixture(t);
  const outside = join(parent, "outside");
  await mkdir(outside, { mode: 0o700 });
  const linked = join(parent, "linked");
  await symlink(outside, linked);
  const regular = join(parent, "regular-file");
  await writeFile(regular, "keep");
  const publicRoot = join(parent, "public");
  await mkdir(publicRoot, { mode: 0o755 });
  await chmod(publicRoot, 0o755);
  for (const directory of [linked, regular, join(parent, "missing", "child"), publicRoot]) {
    const store = new FileEvidenceBlobStore({ directory, maxBytesPerFile: 4096 });
    await assert.rejects(store.put(descriptor(), png), errorCode("storage_failure"));
    await assert.rejects(store.read(descriptor()), errorCode("storage_failure"));
    await assert.rejects(store.remove(key), errorCode("storage_failure"));
  }
  assert.deepEqual(await readdir(outside), []);
  assert.equal(await readFile(regular, "utf8"), "keep");
  assert.equal((await lstat(publicRoot)).mode & 0o7777, 0o755);
});

test("constructor requires an absolute root and an explicit positive safe maximum", () => {
  for (const options of [undefined, null, {}, { directory: "relative", maxBytesPerFile: 100 },
    ...[undefined, 0, -1, 1.1, Number.NaN, Infinity, Number.MAX_SAFE_INTEGER + 1].map((maxBytesPerFile) => ({ directory: "/private/tmp/example", maxBytesPerFile }))]) {
    assert.throws(() => new FileEvidenceBlobStore(options), errorCode("invalid_configuration"));
  }
});

async function fileHandlePrototype(parent) {
  const path = join(parent, "failure-injection-probe");
  const handle = await open(path, "wx", 0o600);
  const prototype = Object.getPrototypeOf(handle);
  await handle.close();
  await rm(path);
  return prototype;
}

test("partial file write failure cannot acknowledge or leave a final/temporary blob", async (t) => {
  const { store, parent, directory } = await fixture(t);
  await store.init();
  const prototype = await fileHandlePrototype(parent);
  const original = prototype.write;
  let writes = 0;
  t.mock.method(prototype, "write", async function (...args) {
    if (++writes === 2) throw Object.assign(new Error("private write error /hidden/path"), { code: "ENOSPC" });
    return original.apply(this, args);
  });
  async function* twoChunks() { yield png.subarray(0, 20); yield png.subarray(20); }
  await assert.rejects(store.put(descriptor(), twoChunks()), errorCode("storage_failure"));
  assert.equal(writes, 2);
  assert.deepEqual(await readdir(directory), []);
  t.mock.restoreAll();
  assert.deepEqual(await store.put(descriptor(), png), { status: "stored" });
});

test("file fsync failure cannot acknowledge or install a final blob", async (t) => {
  const { store, parent, directory } = await fixture(t);
  await store.init();
  const prototype = await fileHandlePrototype(parent);
  const original = prototype.sync;
  let injected = 0;
  t.mock.method(prototype, "sync", async function () {
    if ((await this.stat()).isFile()) {
      injected++;
      throw Object.assign(new Error("private fsync error /hidden/path"), { code: "EIO" });
    }
    return original.call(this);
  });
  await assert.rejects(store.put(descriptor(), png), errorCode("storage_failure"));
  assert.equal(injected, 1);
  assert.deepEqual(await readdir(directory), []);
  t.mock.restoreAll();
  assert.deepEqual(await store.put(descriptor(), png), { status: "stored" });
});

test("atomic commit failure cannot acknowledge or retain the staged file", async (t) => {
  const { store, directory } = await fixture(t);
  await store.init();
  const mocked = t.mock.method(fs, "link", async () => {
    throw Object.assign(new Error("private link error /hidden/path"), { code: "ENOSPC" });
  });
  await assert.rejects(store.put(descriptor(), png), errorCode("storage_failure"));
  assert.equal(mocked.mock.callCount(), 1);
  assert.deepEqual(await readdir(directory), []);
  t.mock.restoreAll();
  assert.deepEqual(await store.put(descriptor(), png), { status: "stored" });
});

test("directory fsync failure withholds ACK; retry verifies and syncs the existing complete file", async (t) => {
  const { store, parent, directory, file } = await fixture(t);
  await store.init();
  const prototype = await fileHandlePrototype(parent);
  const original = prototype.sync;
  let directories = 0;
  let files = 0;
  let failDirectory = true;
  t.mock.method(prototype, "sync", async function () {
    if ((await this.stat()).isDirectory()) {
      directories++;
      if (failDirectory) throw Object.assign(new Error("private directory fsync error"), { code: "EIO" });
    } else {
      files++;
    }
    return original.call(this);
  });
  await assert.rejects(store.put(descriptor(), png), errorCode("storage_failure"));
  assert.deepEqual(await readFile(file()), png);
  assert.deepEqual(await readdir(directory), [`${key}.blob`]);
  assert.equal(directories, 1);
  assert.equal(files, 1);
  failDirectory = false;
  assert.deepEqual(await store.put(descriptor(), png), { status: "reused" });
  assert.equal(directories, 2);
  assert.equal(files, 3, "retry synchronizes both staging and verified existing content");
});

test("failed delete directory fsync remains retryable even when the file is already absent", async (t) => {
  const { store, parent } = await fixture(t);
  await store.put(descriptor(), png);
  const prototype = await fileHandlePrototype(parent);
  const original = prototype.sync;
  let syncs = 0;
  const mocked = t.mock.method(prototype, "sync", async function () {
    syncs++;
    if (syncs === 1) throw Object.assign(new Error("private delete fsync error"), { code: "EIO" });
    return original.call(this);
  });
  await assert.rejects(store.remove(key), errorCode("storage_failure"));
  assert.equal(await store.read(descriptor()), null);
  await store.remove(key);
  assert.equal(mocked.mock.callCount(), 2);
});
