import { createHash, randomUUID } from "node:crypto";
import { constants, type Stats } from "node:fs";
import { lstat, link, mkdir, open, unlink, type FileHandle } from "node:fs/promises";
import { dirname, isAbsolute, join, resolve } from "node:path";

export interface EvidenceBlobDescriptor {
  readonly storageKey: string;
  readonly contentHash: string;
  readonly byteSize: number;
  readonly mimeType: "image/jpeg" | "image/png" | "image/webp";
}

export interface EvidenceBlobStore {
  put(
    descriptor: EvidenceBlobDescriptor,
    body: Uint8Array | AsyncIterable<Uint8Array>,
  ): Promise<{ status: "stored" | "reused" }>;
  read(descriptor: EvidenceBlobDescriptor): Promise<Uint8Array | null>;
  remove(storageKey: string): Promise<void>;
}

export type EvidenceBlobErrorCode =
  | "invalid_configuration"
  | "invalid_storage_key"
  | "invalid_descriptor"
  | "invalid_body"
  | "size_mismatch"
  | "hash_mismatch"
  | "mime_mismatch"
  | "corrupt_existing"
  | "storage_failure";

/** Public errors deliberately contain neither an OS cause nor filesystem paths. */
export class EvidenceBlobError extends Error {
  constructor(readonly code: EvidenceBlobErrorCode) {
    super(`Evidence blob operation failed: ${code}`);
    this.name = "EvidenceBlobError";
  }
}

const HEX_KEY = /^[a-f0-9]{64}$/;
const DIRECTORY_FLAGS = constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW;
const READ_FLAGS = constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK;
const WRITE_FLAGS = constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW;
const READ_CHUNK_BYTES = 64 * 1024;

function hasCode(error: unknown, code: string): boolean {
  return typeof error === "object" && error !== null && "code" in error && error.code === code;
}

function publicError(error: unknown): EvidenceBlobError {
  return error instanceof EvidenceBlobError ? error : new EvidenceBlobError("storage_failure");
}

async function closeFile(handle: FileHandle): Promise<void> {
  try {
    await handle.close();
  } catch (error) {
    throw publicError(error);
  }
}

function validateKey(key: string): void {
  if (typeof key !== "string" || !HEX_KEY.test(key)) {
    throw new EvidenceBlobError("invalid_storage_key");
  }
}

function sameIdentity(left: Stats, right: Stats): boolean {
  return left.dev === right.dev && left.ino === right.ino;
}

function privateDirectory(stats: Stats): boolean {
  return stats.isDirectory() && (stats.mode & 0o7777) === 0o700 &&
    (typeof process.getuid !== "function" || stats.uid === process.getuid());
}

/**
 * Detect only signatures and container envelopes. This is NOT a pixel decoder,
 * PNG CRC validator, JPEG scan validator, or compressed WebP payload validator.
 * Image rendering must retain its own decoder limits/safe rendering boundary.
 */
function containerMime(header: Buffer, tail: Buffer, size: number): EvidenceBlobDescriptor["mimeType"] | null {
  if (size >= 4 && header[0] === 0xff && header[1] === 0xd8 && header[2] === 0xff &&
      tail[tail.length - 2] === 0xff && tail[tail.length - 1] === 0xd9) {
    return "image/jpeg";
  }
  if (size >= 45 && header.subarray(0, 8).equals(Buffer.from("89504e470d0a1a0a", "hex")) &&
      header.readUInt32BE(8) === 13 && header.toString("latin1", 12, 16) === "IHDR" &&
      header.readUInt32BE(16) > 0 && header.readUInt32BE(20) > 0 &&
      tail.equals(Buffer.from("0000000049454e44ae426082", "hex"))) {
    return "image/png";
  }
  if (size >= 26 && header.toString("latin1", 0, 4) === "RIFF" &&
      header.toString("latin1", 8, 12) === "WEBP" && header.readUInt32LE(4) + 8 === size) {
    const chunkKind = header.toString("latin1", 12, 16);
    const chunkSize = header.readUInt32LE(16);
    if (chunkSize + (chunkSize % 2) + 20 <= size &&
        ((chunkKind === "VP8 " && chunkSize >= 10) ||
         (chunkKind === "VP8L" && chunkSize >= 5) ||
         (chunkKind === "VP8X" && chunkSize === 10))) {
      return "image/webp";
    }
  }
  return null;
}

class ContentCheck {
  private readonly hash = createHash("sha256");
  private header = Buffer.alloc(0);
  private tail = Buffer.alloc(0);
  private size = 0;

  constructor(private readonly expected: EvidenceBlobDescriptor) {}

  add(chunk: Uint8Array): void {
    if (chunk.byteLength > this.expected.byteSize - this.size) {
      throw new EvidenceBlobError("size_mismatch");
    }
    this.size += chunk.byteLength;
    this.hash.update(chunk);
    if (this.header.length < 64) {
      this.header = Buffer.concat([this.header, chunk.subarray(0, 64 - this.header.length)]);
    }
    this.tail = Buffer.concat([this.tail, chunk.subarray(Math.max(0, chunk.byteLength - 12))]).subarray(-12);
  }

  finish(): void {
    if (this.size !== this.expected.byteSize) throw new EvidenceBlobError("size_mismatch");
    if (this.hash.digest("hex") !== this.expected.contentHash) throw new EvidenceBlobError("hash_mismatch");
    if (containerMime(this.header, this.tail, this.size) !== this.expected.mimeType) {
      throw new EvidenceBlobError("mime_mismatch");
    }
  }
}

/**
 * Private, immutable, create-only blob adapter for a trusted operator directory.
 * The directory's parents must be operator-controlled; Node has no portable
 * openat API to defend against a hostile same-UID process renaming ancestors.
 * No student path, authorization decision, key derivation or retention policy
 * belongs here. Metadata transactions and ACK generation are the caller's job.
 */
export class FileEvidenceBlobStore implements EvidenceBlobStore {
  private readonly directory: string;
  private readonly maxBytesPerFile: number;
  private rootIdentity: Stats | undefined;
  private initializing: Promise<void> | undefined;

  constructor(options: { directory: string; maxBytesPerFile: number }) {
    if (!options || typeof options.directory !== "string" || !isAbsolute(options.directory) ||
        !Number.isSafeInteger(options.maxBytesPerFile) || options.maxBytesPerFile <= 0 ||
        ![constants.O_NOFOLLOW, constants.O_DIRECTORY, constants.O_NONBLOCK].every((flag) => Number.isInteger(flag) && flag > 0)) {
      throw new EvidenceBlobError("invalid_configuration");
    }
    this.directory = resolve(options.directory);
    this.maxBytesPerFile = options.maxBytesPerFile;
  }

  /** Optional eager setup; all operations also initialize lazily. Parents must exist. */
  async init(): Promise<void> {
    if (this.rootIdentity) return;
    if (!this.initializing) {
      this.initializing = this.initialize().catch((error: unknown) => {
        this.initializing = undefined;
        throw publicError(error);
      });
    }
    await this.initializing;
  }

  private async initialize(): Promise<void> {
    try {
      await mkdir(this.directory, { mode: 0o700 });
    } catch (error) {
      if (!hasCode(error, "EEXIST")) throw error;
    }
    const handle = await open(this.directory, DIRECTORY_FLAGS);
    let identity: Stats;
    try {
      const stats = await handle.stat();
      if (!privateDirectory(stats)) throw new EvidenceBlobError("storage_failure");
      // Existing directories are never chmodded: this must be a dedicated root.
      await handle.sync();
      identity = stats;
    } finally {
      await handle.close();
    }
    // Sync the operator-controlled parent too, so creating the private root is
    // durable before a blob in that root can receive a storage acknowledgment.
    const parent = await open(dirname(this.directory), constants.O_RDONLY | constants.O_DIRECTORY);
    try {
      await parent.sync();
    } finally {
      await parent.close();
    }
    this.rootIdentity = identity;
  }

  private descriptor(input: EvidenceBlobDescriptor): EvidenceBlobDescriptor {
    if (!input || typeof input !== "object") throw new EvidenceBlobError("invalid_descriptor");
    validateKey(input.storageKey);
    if (typeof input.contentHash !== "string" || !HEX_KEY.test(input.contentHash) ||
        !Number.isSafeInteger(input.byteSize) || input.byteSize <= 0 || input.byteSize > this.maxBytesPerFile ||
        !["image/jpeg", "image/png", "image/webp"].includes(input.mimeType)) {
      throw new EvidenceBlobError("invalid_descriptor");
    }
    // Caller mutation during streaming must not change the destination or checks.
    return { storageKey: input.storageKey, contentHash: input.contentHash, byteSize: input.byteSize, mimeType: input.mimeType };
  }

  private path(storageKey: string): string {
    return join(this.directory, `${storageKey}.blob`);
  }

  private async assertRoot(): Promise<void> {
    const stats = await lstat(this.directory);
    if (!this.rootIdentity || !privateDirectory(stats) || !sameIdentity(stats, this.rootIdentity)) {
      throw new EvidenceBlobError("storage_failure");
    }
  }

  private async syncDirectory(): Promise<void> {
    const handle = await open(this.directory, DIRECTORY_FLAGS);
    try {
      const stats = await handle.stat();
      if (!this.rootIdentity || !privateDirectory(stats) || !sameIdentity(stats, this.rootIdentity)) {
        throw new EvidenceBlobError("storage_failure");
      }
      await handle.sync();
    } finally {
      await handle.close();
    }
  }

  async put(input: EvidenceBlobDescriptor, body: Uint8Array | AsyncIterable<Uint8Array>): Promise<{ status: "stored" | "reused" }> {
    const descriptor = this.descriptor(input);
    if (body instanceof Uint8Array && body.byteLength !== descriptor.byteSize) {
      throw new EvidenceBlobError("size_mismatch");
    }
    if (!(body instanceof Uint8Array) && (!body || typeof body[Symbol.asyncIterator] !== "function")) {
      throw new EvidenceBlobError("invalid_body");
    }
    // Direct input is captured before the first await; yielded chunks are copied below.
    const source = body instanceof Uint8Array ? [Buffer.from(body)] : body;
    let handle: FileHandle | undefined;
    let temporary: { path: string; identity: Stats } | undefined;
    try {
      await this.init();
      await this.assertRoot();
      const temporaryPath = join(this.directory, `.tmp-${descriptor.storageKey}-${randomUUID()}`);
      handle = await open(temporaryPath, WRITE_FLAGS, 0o600);
      temporary = { path: temporaryPath, identity: await handle.stat() };
      if ((temporary.identity.mode & 0o7777) !== 0o600) throw new EvidenceBlobError("storage_failure");
      const check = new ContentCheck(descriptor);
      for await (const supplied of source) {
        if (!(supplied instanceof Uint8Array)) throw new EvidenceBlobError("invalid_body");
        if (supplied.byteLength > descriptor.byteSize) throw new EvidenceBlobError("size_mismatch");
        const chunk = Buffer.from(supplied);
        check.add(chunk);
        let offset = 0;
        while (offset < chunk.byteLength) {
          const { bytesWritten } = await handle.write(chunk, offset, chunk.byteLength - offset);
          if (bytesWritten <= 0) throw new EvidenceBlobError("storage_failure");
          offset += bytesWritten;
        }
      }
      check.finish();
      await handle.sync();
      await handle.close();
      handle = undefined;
      await this.assertRoot();
      let status: "stored" | "reused" = "stored";
      try {
        // link() atomically creates the final entry and never replaces EEXIST.
        await link(temporary.path, this.path(descriptor.storageKey));
      } catch (error) {
        if (!hasCode(error, "EEXIST")) throw error;
        if (await this.readVerified(descriptor, true) === null) throw new EvidenceBlobError("storage_failure");
        status = "reused";
      }
      await this.cleanupTemporary(temporary);
      temporary = undefined;
      await this.syncDirectory();
      return { status };
    } catch (error) {
      throw publicError(error);
    } finally {
      try {
        if (handle) await closeFile(handle);
      } finally {
        if (temporary) await this.cleanupTemporary(temporary);
      }
    }
  }

  private async cleanupTemporary(temporary: { path: string; identity: Stats }): Promise<void> {
    try {
      await this.assertRoot();
      let current: Stats;
      try {
        current = await lstat(temporary.path);
      } catch (error) {
        if (hasCode(error, "ENOENT")) return;
        throw error;
      }
      if (!current.isFile() || !sameIdentity(current, temporary.identity)) {
        throw new EvidenceBlobError("storage_failure");
      }
      await unlink(temporary.path);
    } catch (error) {
      throw publicError(error);
    }
  }

  private async readVerified(descriptor: EvidenceBlobDescriptor, syncForReuse = false): Promise<Uint8Array | null> {
    await this.assertRoot();
    let handle: FileHandle;
    try {
      handle = await open(this.path(descriptor.storageKey), READ_FLAGS);
    } catch (error) {
      if (hasCode(error, "ENOENT")) return null;
      if (hasCode(error, "ELOOP")) throw new EvidenceBlobError("corrupt_existing");
      throw error;
    }
    try {
      const stats = await handle.stat();
      if (!stats.isFile() || (stats.mode & 0o7777) !== 0o600 || stats.size !== descriptor.byteSize) {
        throw new EvidenceBlobError("corrupt_existing");
      }
      const chunks: Buffer[] = [];
      const buffer = Buffer.alloc(Math.min(READ_CHUNK_BYTES, descriptor.byteSize + 1));
      const check = new ContentCheck(descriptor);
      while (true) {
        const { bytesRead } = await handle.read(buffer, 0, buffer.byteLength, null);
        if (bytesRead === 0) break;
        const chunk = Buffer.from(buffer.subarray(0, bytesRead));
        check.add(chunk);
        chunks.push(chunk);
      }
      check.finish();
      const after = await handle.stat();
      if (after.size !== descriptor.byteSize || (after.mode & 0o7777) !== 0o600) {
        throw new EvidenceBlobError("corrupt_existing");
      }
      if (syncForReuse) await handle.sync();
      return new Uint8Array(Buffer.concat(chunks));
    } catch (error) {
      if (error instanceof EvidenceBlobError) throw new EvidenceBlobError("corrupt_existing");
      throw error;
    } finally {
      await handle.close();
    }
  }

  async read(input: EvidenceBlobDescriptor): Promise<Uint8Array | null> {
    const descriptor = this.descriptor(input);
    try {
      await this.init();
      return await this.readVerified(descriptor);
    } catch (error) {
      throw publicError(error);
    }
  }

  async remove(storageKey: string): Promise<void> {
    validateKey(storageKey);
    try {
      await this.init();
      await this.assertRoot();
      const target = this.path(storageKey);
      let stats: Stats;
      try {
        stats = await lstat(target);
      } catch (error) {
        if (hasCode(error, "ENOENT")) {
          // A previous unlink may have succeeded before directory fsync failed.
          await this.syncDirectory();
          return;
        }
        throw error;
      }
      // Never follow a link, delete a directory or traverse any caller path.
      if (!stats.isFile()) throw new EvidenceBlobError("corrupt_existing");
      await unlink(target);
      await this.syncDirectory();
    } catch (error) {
      throw publicError(error);
    }
  }
}
