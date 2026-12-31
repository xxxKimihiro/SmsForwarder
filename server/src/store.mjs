import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';

const DEFAULT_LIMIT = 200;
const MAX_LIMIT = 500;

export class MessageStore {
  constructor(dbPath) {
    if (dbPath !== ':memory:') {
      fs.mkdirSync(path.dirname(dbPath), { recursive: true });
    }
    this.db = new DatabaseSync(dbPath);
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA synchronous = NORMAL;
      PRAGMA busy_timeout = 5000;

      CREATE TABLE IF NOT EXISTS messages (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        peer_id TEXT NOT NULL UNIQUE,
        type TEXT NOT NULL DEFAULT 'sms',
        sender TEXT NOT NULL DEFAULT '',
        content TEXT NOT NULL DEFAULT '',
        sim_slot INTEGER NOT NULL DEFAULT -1,
        sim_info TEXT NOT NULL DEFAULT '',
        sub_id INTEGER NOT NULL DEFAULT 0,
        call_type INTEGER NOT NULL DEFAULT 0,
        time INTEGER NOT NULL,
        device_mark TEXT NOT NULL DEFAULT '',
        created_at INTEGER NOT NULL
      );

      CREATE INDEX IF NOT EXISTS idx_messages_time_id ON messages(time ASC, id ASC);
      CREATE INDEX IF NOT EXISTS idx_messages_type_time ON messages(type, time DESC);
      CREATE INDEX IF NOT EXISTS idx_messages_device_time ON messages(device_mark, time DESC);
    `);

    this._stmtFindByPeerId = this.db.prepare('SELECT id FROM messages WHERE peer_id = ? LIMIT 1');
    this._stmtInsert = this.db.prepare(`
      INSERT INTO messages (
        peer_id, type, sender, content, sim_slot, sim_info, sub_id, call_type, time, device_mark, created_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `);
    this._stmtListSince = this.db.prepare(`
      SELECT id, peer_id, type, sender, content, sim_slot, sim_info, sub_id, call_type, time, device_mark
      FROM messages
      WHERE id > ?
      ORDER BY id ASC
      LIMIT ?
    `);
    this._stmtDeleteById = this.db.prepare('DELETE FROM messages WHERE id = ?');
  }

  ingest(data) {
    const peerId = String(data?.peer_id || '').trim();
    if (!peerId) {
      throw new Error('peer_id required');
    }

    const existing = this._stmtFindByPeerId.get(peerId);
    if (existing && existing.id > 0) {
      return {
        ingested: false,
        duplicate: true,
        msg_id: Number(existing.id),
      };
    }

    const now = Date.now();
    const rawTime = Number(data?.time || 0);
    const time = Number.isFinite(rawTime) && rawTime > 0 ? Math.trunc(rawTime) : now;
    const type = String(data?.type || '').trim() || 'sms';
    const sender = String(data?.from ?? '');
    const content = String(data?.content ?? '');
    const simSlot = Number.isFinite(Number(data?.sim_slot)) ? Math.trunc(Number(data.sim_slot)) : -1;
    const simInfo = String(data?.sim_info ?? '');
    const subId = Number.isFinite(Number(data?.sub_id)) ? Math.trunc(Number(data.sub_id)) : 0;
    const callType = Number.isFinite(Number(data?.call_type)) ? Math.trunc(Number(data.call_type)) : 0;
    const deviceMark = String(data?.device_mark ?? '').trim();

    try {
      const res = this._stmtInsert.run(
        peerId,
        type,
        sender,
        content,
        simSlot,
        simInfo,
        subId,
        callType,
        time,
        deviceMark,
        now
      );
      return {
        ingested: true,
        duplicate: false,
        msg_id: Number(res.lastInsertRowid),
      };
    } catch (err) {
      // Handle rare concurrent UNIQUE race cleanly
      if (String(err?.message || '').includes('UNIQUE')) {
        const dup = this._stmtFindByPeerId.get(peerId);
        return {
          ingested: false,
          duplicate: true,
          msg_id: Number(dup?.id || 0),
        };
      }
      throw err;
    }
  }

  listSince(_sinceTime = 0, sinceMsgId = 0, limit = DEFAULT_LIMIT) {
    const rawId = typeof sinceMsgId === 'bigint' ? sinceMsgId : String(sinceMsgId ?? '').trim();
    const sId =
      typeof rawId === 'bigint'
        ? (rawId > 0n ? rawId : 0n)
        : (/^[1-9]\d*$/.test(rawId) ? BigInt(rawId) : 0n);
    let lim = Number.isFinite(Number(limit)) ? Math.trunc(Number(limit)) : DEFAULT_LIMIT;
    if (lim <= 0) lim = DEFAULT_LIMIT;
    if (lim > MAX_LIMIT) lim = MAX_LIMIT;

    const rows = this._stmtListSince.all(sId, lim);
    return rows.map(rowToPeerMessage);
  }

  queryMessages({ q = '', type = '', device = '', limit = 50, offset = 0 } = {}) {
    const where = [];
    const params = [];

    if (type && type !== 'all') {
      where.push('type = ?');
      params.push(type);
    }
    if (device && device !== 'all') {
      where.push('device_mark = ?');
      params.push(device);
    }
    if (q && q.trim()) {
      const like = `%${q.trim()}%`;
      where.push('(content LIKE ? OR sender LIKE ? OR sim_info LIKE ? OR device_mark LIKE ?)');
      params.push(like, like, like, like);
    }

    const whereSql = where.length ? `WHERE ${where.join(' AND ')}` : '';
    const lim = Math.min(Math.max(Number.parseInt(String(limit), 10) || 50, 1), 200);
    const off = Math.max(Number.parseInt(String(offset), 10) || 0, 0);

    const totalRow = this.db
      .prepare(`SELECT COUNT(*) AS cnt FROM messages ${whereSql}`)
      .get(...params);

    const rows = this.db
      .prepare(
        `SELECT id, peer_id, type, sender, content, sim_slot, sim_info, sub_id, call_type, time, device_mark, created_at
         FROM messages ${whereSql}
         ORDER BY time DESC, id DESC
         LIMIT ? OFFSET ?`
      )
      .all(...params, lim, off);

    return {
      total: Number(totalRow?.cnt || 0),
      limit: lim,
      offset: off,
      items: rows.map((r) => ({
        ...rowToPeerMessage(r),
        created_at: Number(r.created_at),
      })),
    };
  }

  getStats() {
    const total = Number(this.db.prepare('SELECT COUNT(*) AS cnt FROM messages').get()?.cnt || 0);
    const byTypeRows = this.db
      .prepare('SELECT type, COUNT(*) AS cnt FROM messages GROUP BY type ORDER BY cnt DESC')
      .all();
    const deviceRows = this.db
      .prepare(
        "SELECT device_mark, COUNT(*) AS cnt, MAX(time) AS last_time FROM messages WHERE device_mark != '' GROUP BY device_mark ORDER BY last_time DESC"
      )
      .all();

    const byType = {};
    for (const row of byTypeRows) {
      byType[row.type] = Number(row.cnt);
    }

    return {
      total,
      by_type: byType,
      devices: deviceRows.map((d) => ({
        device_mark: d.device_mark,
        count: Number(d.cnt),
        last_time: Number(d.last_time),
      })),
    };
  }

  deleteById(id) {
    const res = this._stmtDeleteById.run(id);
    return Number(res.changes || 0) > 0;
  }

  close() {
    this.db.close();
  }
}

function rowToPeerMessage(row) {
  return {
    peer_id: row.peer_id,
    msg_id: Number(row.id),
    type: row.type,
    from: row.sender,
    content: row.content,
    sim_slot: Number(row.sim_slot),
    sim_info: row.sim_info,
    sub_id: Number(row.sub_id),
    call_type: Number(row.call_type),
    time: Number(row.time),
    device_mark: row.device_mark,
  };
}
