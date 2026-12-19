import { BlobPreconditionFailedError, get, put } from '@vercel/blob';
import { setTimeout as delay } from 'node:timers/promises';
import { issue } from './input.js';

export function openBlobStore({ token, prefix = 'voice-desk', read = get, write = put } = {}) {
  const pathname = kind => prefix + '/' + kind + '.json';
  const access = { access: 'private', ...(token ? { token } : {}) };

  async function load(kind) {
    const object = await read(pathname(kind), { ...access, useCache: false, abortSignal: AbortSignal.timeout(5000) });
    if (!object) return { rows: new Map(), etag: undefined };
    if (!object.stream) throw issue('Voice Desk could not read its stored records.', 503);
    const data = await new Response(object.stream).json();
    return { rows: new Map(data.map(row => [row.id, row])), etag: object.blob.etag };
  }

  async function mutate(kind, apply) {
    for (let attempt = 0; attempt < 5; attempt++) {
      const { rows, etag } = await load(kind);
      const { changed, result } = apply(rows);
      if (!changed) return result;
      try {
        await write(pathname(kind), JSON.stringify(Array.from(rows.values())), {
          ...access, contentType: 'application/json', addRandomSuffix: false,
          allowOverwrite: Boolean(etag), ...(etag ? { ifMatch: etag } : {}),
          abortSignal: AbortSignal.timeout(5000),
        });
        return result;
      } catch (error) {
        if (!(error instanceof BlobPreconditionFailedError) && (etag || !/already exists/i.test(error.message))) throw error;
        await delay(35 * (attempt + 1));
      }
    }
    throw issue('Voice Desk storage is busy. Please try again.', 503);
  }

  const save = (rows, id, value) => {
    const result = { ...value, id, created: value.created || new Date().toISOString() };
    rows.set(id, result);
    return { changed: true, result };
  };

  return {
    async get(kind, id) { return (await load(kind)).rows.get(id) || null; },
    put: (kind, id, data) => mutate(kind, rows => save(rows, id, data)),
    insert: (kind, id, data) => mutate(kind, rows => rows.has(id) ?
      { changed: false, result: null } : save(rows, id, data)),
    async list(kind, limit = 60) {
      const { rows } = await load(kind);
      return Array.from(rows.values()).sort((a, b) => b.created.localeCompare(a.created) || a.id.localeCompare(b.id)).slice(0, limit);
    },
    take(kind, id) {
      return mutate(kind, rows => {
        const result = rows.get(id) || null;
        return { changed: rows.delete(id), result };
      });
    },
    updateIf(kind, id, check, patch) {
      return mutate(kind, rows => {
        const before = rows.get(id);
        return before && check(before) ? save(rows, id, { ...before, ...patch }) : { changed: false, result: null };
      });
    },
    update(kind, id, patch) { return this.updateIf(kind, id, () => true, patch); },
    delete(kind, id) { return this.take(kind, id); },
    close() {},
  };
}
