import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';

export function openStore(directory) {
  mkdirSync(directory, { recursive: true, mode: 0o700 });
  const db = new DatabaseSync(join(directory, 'desk.sqlite'), { timeout: 5000 });
  db.exec(`PRAGMA journal_mode=WAL;
    PRAGMA busy_timeout=5000;
    CREATE TABLE IF NOT EXISTS records (
      kind TEXT NOT NULL, id TEXT NOT NULL, created TEXT NOT NULL, value TEXT NOT NULL,
      PRIMARY KEY (kind, id)
    );
    CREATE INDEX IF NOT EXISTS records_by_date ON records(kind, created DESC);`);
  const one = db.prepare('SELECT value FROM records WHERE kind = ? AND id = ?');
  const put = db.prepare(`INSERT INTO records VALUES (?, ?, ?, ?) ON CONFLICT(kind, id)
    DO UPDATE SET value = excluded.value`);
  const insert = db.prepare('INSERT OR IGNORE INTO records VALUES (?, ?, ?, ?)');
  const many = db.prepare('SELECT value FROM records WHERE kind = ? ORDER BY created DESC, id LIMIT ?');
  const remove = db.prepare('DELETE FROM records WHERE kind = ? AND id = ?');
  const unpack = row => row ? JSON.parse(row.value) : null;
  const get = (kind, id) => unpack(one.get(kind, id));
  const write = (statement, kind, id, value) => {
    const row = { ...value, id, created: value.created || new Date().toISOString() };
    const result = statement.run(kind, id, row.created, JSON.stringify(row));
    return result.changes ? row : null;
  };
  return {
    get,
    put: (kind, id, value) => write(put, kind, id, value),
    insert: (kind, id, value) => write(insert, kind, id, value),
    list: (kind, limit = 60) => many.all(kind, limit).map(unpack),
    delete: (kind, id) => remove.run(kind, id),
    take(kind, id) {
      const before = get(kind, id);
      if (before) remove.run(kind, id);
      return before;
    },
    updateIf(kind, id, check, patch) {
      const before = get(kind, id);
      return before && check(before) ? write(put, kind, id, { ...before, ...patch }) : null;
    },
    update(kind, id, patch) { return this.updateIf(kind, id, () => true, patch); },
    close: () => db.close(),
  };
}
