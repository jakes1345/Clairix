package app.clairix.comms

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import uniffi.clairix_comms_crypto.SealingPrekey

/**
 * Contacts, conversations and the outboxes (one-to-one messages, and the
 * group outbox's row per member), in the app's private database.
 *
 * The database is SQLCipher, every page encrypted under a key [CommsDb] makes
 * and keeps wrapped by the Keystore, so contact keys, numbers, timestamps and
 * status can be queried as plain columns while the file itself is ciphertext.
 * Message bodies are encrypted once more under the Keystore key, as they were
 * before the file was.
 */
class CommsStore(
    context: Context,
    /** The database file; another name only in tests, which must not touch the app's own. */
    name: String = CommsDb.NAME
) : SQLiteOpenHelper(
    context.applicationContext, name, CommsDb.password(context, DB_VERSION, name), null, DB_VERSION, 0, null, WaitForTheLock, false
) {

    /**
     * A write in flight on the store the vault just closed (the last of an
     * envelope being handled as the screen went off) holds the file's lock
     * for a moment. The store the unlock opens waits for it rather than fail
     * at once: from the first statement, which is SQLCipher checking the key
     * (`SELECT COUNT(*) FROM sqlite_schema`) right after this hook runs, so
     * before onConfigure could set it (SoakTest, API 33: "database is locked").
     */
    private object WaitForTheLock : SQLiteDatabaseHook {
        override fun preKey(connection: SQLiteConnection) {}
        override fun postKey(connection: SQLiteConnection) {
            connection.executeForLong("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS", null, null)
        }
    }

    /**
     * Deleted rows are overwritten, not just unlinked: a disappearing message, a
     * wiped conversation or a deleted contact leaves nothing in the file's free
     * pages for someone who later has the file and its key.
     */
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
    }

    /**
     * Closed when the vault sealed. SQLiteOpenHelper would quietly open the
     * file again for anyone still holding this store (a send that began just
     * before the screen went off), alongside the store the next unlock opens:
     * two connections, and the newer one found the file locked (SoakTest, API
     * 33). A closed store stays closed; using it reads as the vault being
     * sealed, which every caller already handles.
     */
    @Volatile
    private var closed = false

    override fun close() {
        closed = true
        // A transaction under way is let finish first. Closed under it, every
        // statement after, the rollback included, failed with "attempt to
        // re-open an already-closed object", so its connection was never let
        // go and kept the file's write lock for good: every store opened
        // after found the file locked (SoakTest, API 33, round 190).
        inUse.writeLock().lock()
        try {
            super.close()
        } finally {
            inUse.writeLock().unlock()
        }
    }

    /** Held (shared) by every transaction under way; [close] takes it whole. */
    private val inUse = java.util.concurrent.locks.ReentrantReadWriteLock()

    /** Starts a write transaction that [close] waits for; end it with [endWrite]. */
    private fun beginWrite(): SQLiteDatabase {
        inUse.readLock().lock()
        try {
            val db = writableDatabase
            db.beginTransaction()
            return db
        } catch (e: Throwable) {
            inUse.readLock().unlock()
            throw e
        }
    }

    private fun endWrite(db: SQLiteDatabase) {
        try {
            db.endTransaction()
        } finally {
            inUse.readLock().unlock()
        }
    }

    override val readableDatabase: SQLiteDatabase
        get() {
            if (closed) throw VaultSealedException()
            return super.readableDatabase
        }

    override val writableDatabase: SQLiteDatabase
        get() {
            if (closed) throw VaultSealedException()
            return super.writableDatabase
        }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE contacts (
                number TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                ed25519 TEXT NOT NULL,
                curve25519 TEXT NOT NULL UNIQUE,
                sealing TEXT NOT NULL,
                signature TEXT NOT NULL,
                verified INTEGER NOT NULL DEFAULT 0,
                key_changed INTEGER NOT NULL DEFAULT 0,
                added_ts INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE messages (
                id TEXT PRIMARY KEY,
                peer TEXT NOT NULL,
                direction TEXT NOT NULL,
                body_enc BLOB NOT NULL,
                ts INTEGER NOT NULL,
                status TEXT NOT NULL,
                read INTEGER NOT NULL DEFAULT 0,
                error TEXT
            )"""
        )
        db.execSQL("CREATE INDEX messages_peer_ts ON messages (peer, ts)")
        // Envelope ids already opened, so a redelivery is never processed twice.
        db.execSQL(
            """CREATE TABLE seen_envelopes (
                id TEXT PRIMARY KEY,
                ts INTEGER NOT NULL
            )"""
        )
        // Every decrypted payload is staged here, in the same transaction that
        // marks its envelope seen, before anything that can fail acts on it.
        // The ratchet has moved on, so this copy is the only one; a row stays
        // until the payload has been processed (or its sender refused).
        db.execSQL(
            """CREATE TABLE pending_inbound (
                id TEXT PRIMARY KEY,
                ts INTEGER NOT NULL,
                sender TEXT NOT NULL,
                payload_enc BLOB NOT NULL
            )"""
        )
        createVersion2(db)
        createVersion3(db)
        createVersion4(db)
        createVersion5(db)
        createVersion6(db)
        createVersion7(db)
        createVersion8(db)
        createVersion9(db)
        createVersion10(db)
        createVersion11(db)
        createVersion12(db)
        createVersion13(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 was the first schema for the end-to-end module. The Twilio-era
        // database (comms.db) is deleted by CommsRepository.init on first run.
        if (oldVersion < 2) createVersion2(db)
        if (oldVersion < 3) createVersion3(db)
        if (oldVersion < 4) createVersion4(db)
        if (oldVersion < 5) createVersion5(db)
        if (oldVersion < 6) createVersion6(db)
        if (oldVersion < 7) createVersion7(db)
        if (oldVersion < 8) createVersion8(db)
        if (oldVersion < 9) createVersion9(db)
        if (oldVersion < 10) createVersion10(db)
        if (oldVersion < 11) createVersion11(db)
        if (oldVersion < 12) createVersion12(db)
        if (oldVersion < 13) createVersion13(db)
    }

    /**
     * The group outbox ([GroupOutbox]): one row per member a group payload is
     * still owed to (an SOS, a group text, a shared threat, a roster change),
     * its payload encrypted like a message body, until the relay takes it, it
     * fails for good or its time is up. And roster numbers ([RosterSync]):
     * the number of each group's roster this phone holds, the newest any
     * member's payload named, and for each member the newest they are known
     * to be in.
     */
    private fun createVersion13(db: SQLiteDatabase) {
        val groups = columnsOf(db, "groups")
        if ("roster_version" !in groups) db.execSQL("ALTER TABLE groups ADD COLUMN roster_version INTEGER NOT NULL DEFAULT 0")
        if ("roster_seen" !in groups) db.execSQL("ALTER TABLE groups ADD COLUMN roster_seen INTEGER NOT NULL DEFAULT 0")
        if ("rv" !in columnsOf(db, "group_members")) db.execSQL("ALTER TABLE group_members ADD COLUMN rv INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS group_outbox (
                id TEXT NOT NULL,
                recipient TEXT NOT NULL,
                gid TEXT NOT NULL,
                batch TEXT NOT NULL,
                kind TEXT NOT NULL,
                recipient_ed TEXT NOT NULL DEFAULT '',
                payload_enc BLOB NOT NULL,
                created INTEGER NOT NULL,
                deadline INTEGER NOT NULL,
                status TEXT NOT NULL DEFAULT 'queued',
                mesh INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0,
                tried_at INTEGER NOT NULL DEFAULT 0,
                error TEXT,
                PRIMARY KEY (id, recipient)
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS group_outbox_batch ON group_outbox (batch)")
        db.execSQL("CREATE INDEX IF NOT EXISTS group_outbox_gid ON group_outbox (gid)")
    }

    /**
     * Blocking and message requests (see [ContactGate]): a contact can be
     * blocked and kept, its conversation a record, or be a request (someone
     * who wrote first and has not been accepted); each contact's row keeps the
     * hash of the newest envelope they sent, which a report names; and the
     * blocked identities have a table of their own, which outlives their
     * contact rows, so what they send after being deleted is still dropped.
     */
    private fun createVersion12(db: SQLiteDatabase) {
        val cols = columnsOf(db, "contacts")
        if ("blocked" !in cols) db.execSQL("ALTER TABLE contacts ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
        if ("request" !in cols) db.execSQL("ALTER TABLE contacts ADD COLUMN request INTEGER NOT NULL DEFAULT 0")
        if ("last_envelope" !in cols) db.execSQL("ALTER TABLE contacts ADD COLUMN last_envelope TEXT")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS blocked_keys (
                id INTEGER PRIMARY KEY,
                ed25519 TEXT NOT NULL,
                curve25519 TEXT NOT NULL,
                number TEXT NOT NULL,
                relay TEXT,
                name TEXT NOT NULL DEFAULT '',
                ts INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS blocked_keys_number ON blocked_keys (number)")
    }

    /**
     * Contacts' passes: the key each contact makes passes with (given inside
     * their messages) and when they made it, so an older one arriving late
     * does not replace a newer; and the contacts not yet given this phone's
     * pass since it was last replaced.
     */
    private fun createVersion11(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS passes (number TEXT PRIMARY KEY, key TEXT NOT NULL, created INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS pass_notices (peer TEXT PRIMARY KEY)")
    }

    /**
     * Moving to another relay: the contacts not yet told this phone's new
     * number and relay (a row goes once the notice is on its way to them), and
     * when each contact last said they moved, so an older notice arriving
     * late cannot send them back.
     */
    private fun createVersion10(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS move_notices (peer TEXT PRIMARY KEY)")
        if ("moved_ts" !in columnsOf(db, "contacts")) db.execSQL("ALTER TABLE contacts ADD COLUMN moved_ts INTEGER NOT NULL DEFAULT 0")
    }

    /**
     * Each contact's current sealing prekey (envelope format 3), as last
     * fetched and checked: envelopes to them are sealed to it.
     */
    private fun createVersion9(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS prekeys (
                number TEXT PRIMARY KEY,
                key TEXT NOT NULL,
                created INTEGER NOT NULL,
                signature TEXT NOT NULL
            )"""
        )
    }

    /**
     * Disappearing messages: how long each message lasts and when it goes, and
     * each conversation's timer with the time it was last changed (a change from
     * the other side applies only if it is newer).
     */
    private fun createVersion8(db: SQLiteDatabase) {
        val cols = columnsOf(db, "messages")
        if ("ttl" !in cols) db.execSQL("ALTER TABLE messages ADD COLUMN ttl INTEGER NOT NULL DEFAULT 0")
        if ("expires_at" !in cols) db.execSQL("ALTER TABLE messages ADD COLUMN expires_at INTEGER")
        db.execSQL("CREATE INDEX IF NOT EXISTS messages_expires ON messages (expires_at) WHERE expires_at IS NOT NULL")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS timers (
                peer TEXT PRIMARY KEY,
                ttl INTEGER NOT NULL,
                ts INTEGER NOT NULL
            )"""
        )
    }

    /** Contacts on other relays: the relay each one is on, null for this phone's own. */
    private fun createVersion7(db: SQLiteDatabase) {
        if ("relay" !in columnsOf(db, "contacts")) db.execSQL("ALTER TABLE contacts ADD COLUMN relay TEXT")
    }

    /**
     * Key changes: the Ed25519 key that signed each staged payload's envelope,
     * and the payloads held back from a contact whose keys changed until the
     * owner verifies or accepts the new ones (see [KeyChangeGuard]).
     */
    private fun createVersion6(db: SQLiteDatabase) {
        if ("sender_ed" !in columnsOf(db, "pending_inbound")) {
            db.execSQL("ALTER TABLE pending_inbound ADD COLUMN sender_ed TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS quarantine (
                id TEXT PRIMARY KEY,
                peer TEXT NOT NULL,
                curve TEXT NOT NULL,
                ts INTEGER NOT NULL,
                payload_enc BLOB NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS quarantine_peer_ts ON quarantine (peer, ts)")
    }

    /** Names of the columns [table] has, so a migration can add one only when it is missing. */
    private fun columnsOf(db: SQLiteDatabase, table: String): Set<String> =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("name")) else null }.toSet()
        }

    /**
     * Organisation groups: the groups this identity is in, their rosters, the
     * threats members shared, and two columns on messages so a group
     * conversation (peer = group id) knows its group and who in it sent what.
     */
    private fun createVersion5(db: SQLiteDatabase) {
        val columns = columnsOf(db, "messages")
        if ("gid" !in columns) db.execSQL("ALTER TABLE messages ADD COLUMN gid TEXT")
        if ("sender" !in columns) db.execSQL("ALTER TABLE messages ADD COLUMN sender TEXT")
        db.execSQL("CREATE INDEX IF NOT EXISTS messages_gid_ts ON messages (gid, ts)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS groups (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_by TEXT NOT NULL,
                created_ts INTEGER NOT NULL,
                my_role TEXT NOT NULL DEFAULT 'MEMBER'
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS group_members (
                gid TEXT NOT NULL,
                number TEXT NOT NULL,
                name TEXT NOT NULL DEFAULT '',
                role TEXT NOT NULL DEFAULT 'MEMBER',
                ed25519 TEXT NOT NULL DEFAULT '',
                added_by TEXT NOT NULL DEFAULT '',
                added_ts INTEGER NOT NULL,
                PRIMARY KEY (gid, number)
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS shared_threats (
                id TEXT PRIMARY KEY,
                gid TEXT NOT NULL,
                from_number TEXT NOT NULL,
                from_name TEXT NOT NULL DEFAULT '',
                ts INTEGER NOT NULL,
                kind TEXT NOT NULL,
                severity TEXT NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                title TEXT NOT NULL DEFAULT '',
                detail TEXT NOT NULL DEFAULT '',
                expires_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS shared_threats_gid_ts ON shared_threats (gid, ts)")
    }

    /**
     * Photos and videos: a message kind (text or media) and the chunks of an
     * inbound file while the rest are still on their way. Chunks are encrypted
     * like bodies; the assembled file goes to [CommsMedia].
     */
    private fun createVersion4(db: SQLiteDatabase) {
        val hasKind = db.rawQuery("PRAGMA table_info(messages)", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("name")) else null }.any { it == "kind" }
        }
        if (!hasKind) db.execSQL("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT '$KIND_TEXT'")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS media_chunks (
                id TEXT NOT NULL,
                idx INTEGER NOT NULL,
                ts INTEGER NOT NULL,
                data_enc BLOB NOT NULL,
                PRIMARY KEY (id, idx)
            )"""
        )
    }

    /** Receipts owed to contacts (sent, and retried, outside the repository lock) and an index for purging. */
    private fun createVersion2(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS receipts (
                peer TEXT NOT NULL,
                id TEXT NOT NULL,
                status TEXT NOT NULL,
                PRIMARY KEY (peer, id)
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS seen_envelopes_ts ON seen_envelopes (ts)")
    }

    /** ClairixCoin: the transfers this phone made and received, one row each. */
    private fun createVersion3(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS transactions (
                id TEXT PRIMARY KEY,
                peer TEXT NOT NULL,
                direction TEXT NOT NULL,
                amount INTEGER NOT NULL,
                ts INTEGER NOT NULL,
                note TEXT NOT NULL,
                txid TEXT NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS transactions_peer_ts ON transactions (peer, ts)")
    }

    // ── Contacts ─────────────────────────────────────────────────────────

    /**
     * Inserts or updates the contact with this number. A different contact that
     * already holds the same Curve25519 key makes this throw
     * [android.database.sqlite.SQLiteConstraintException] rather than silently
     * deleting that contact, which is what SQLite's REPLACE would do.
     *
     * A new row takes [Contact.blocked] and [Contact.request] from [c]; an
     * existing row keeps its own, which only [setRequest], [markBlocked] and
     * [setBlocked] change, so a copy read before the owner blocked or accepted
     * someone cannot undo it.
     */
    fun upsertContact(c: Contact) {
        val values = ContentValues().apply {
            put("number", c.number)
            put("name", c.name)
            put("ed25519", c.ed25519)
            put("curve25519", c.curve25519)
            put("sealing", c.sealing)
            put("signature", c.signature)
            put("verified", if (c.verified) 1 else 0)
            put("key_changed", if (c.keyChanged) 1 else 0)
            put("added_ts", c.addedTs)
            if (c.relay != null) put("relay", c.relay) else putNull("relay")
        }
        val db = beginWrite()
        try {
            val updated = db.update("contacts", values, "number = ?", arrayOf(c.number))
            if (updated == 0) {
                values.put("blocked", if (c.blocked) 1 else 0)
                values.put("request", if (c.request) 1 else 0)
                db.insertOrThrow("contacts", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    /**
     * The contact with this number. A blocked contact and a message request
     * are not contacts to the rest of the app (nothing is sent to them, no
     * receipt, no group message, no notice), so they are not returned here;
     * [contactEntry] returns any row.
     */
    fun contact(number: String): Contact? =
        readableDatabase.query("contacts", null, "number = ? AND $ACTIVE", arrayOf(number), null, null, null).use { c ->
            if (c.moveToFirst()) readContact(c) else null
        }

    /** The row with this number whatever it is: a contact, a blocked contact kept as a record, or a message request. */
    fun contactEntry(number: String): Contact? =
        readableDatabase.query("contacts", null, "number = ?", arrayOf(number), null, null, null).use { c ->
            if (c.moveToFirst()) readContact(c) else null
        }

    /** The row holding this Curve25519 key, blocked or a request included: what an envelope's sender is matched against. */
    fun contactByCurve(curve25519: String): Contact? =
        readableDatabase.query("contacts", null, "curve25519 = ?", arrayOf(curve25519), null, null, null).use { c ->
            if (c.moveToFirst()) readContact(c) else null
        }

    /** Every contact; not blocked contacts or message requests (see [contact]). */
    fun contacts(): List<Contact> = contactsWhere(ACTIVE)

    /** The message requests: people who wrote first and have not been accepted. */
    fun requestContacts(): List<Contact> = contactsWhere("request = 1 AND blocked = 0")

    /** The blocked contacts kept as a record. */
    fun blockedContacts(): List<Contact> = contactsWhere("blocked = 1")

    private fun contactsWhere(where: String): List<Contact> =
        readableDatabase.query("contacts", null, where, null, null, null, "name COLLATE NOCASE ASC").use { c ->
            val out = ArrayList<Contact>()
            while (c.moveToNext()) out += readContact(c)
            out
        }

    /** Makes [number] a message request, or (accepted) an ordinary contact. */
    fun setRequest(number: String, request: Boolean) {
        writableDatabase.update("contacts", ContentValues().apply { put("request", if (request) 1 else 0) }, "number = ?", arrayOf(number))
    }

    /**
     * Marks [number] blocked and kept, and forgets everything still owed to
     * them or held from them: receipts, a notice of this phone's pass or move,
     * payloads held for review. Their conversation stays.
     */
    fun markBlocked(number: String) {
        val db = beginWrite()
        try {
            db.update("contacts", ContentValues().apply { put("blocked", 1) }, "number = ?", arrayOf(number))
            db.delete("receipts", "peer = ?", arrayOf(number))
            db.delete("pass_notices", "peer = ?", arrayOf(number))
            db.delete("move_notices", "peer = ?", arrayOf(number))
            db.delete("quarantine", "peer = ?", arrayOf(number))
            keepAsRecord(db, number)
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    /**
     * A blocked conversation is kept as a record, so nothing in it disappears
     * any more: the sender chose each message's timer, and a threat sent on a
     * five-minute timer must not delete itself from the evidence. Every
     * message's timer and running clock, and the conversation's timer, go.
     */
    private fun keepAsRecord(db: SQLiteDatabase, number: String) {
        db.execSQL("UPDATE messages SET ttl = 0, expires_at = NULL WHERE peer = ? AND (ttl > 0 OR expires_at IS NOT NULL)", arrayOf(number))
        db.delete("timers", "peer = ?", arrayOf(number))
    }

    /** Whether [number]'s row is a blocked contact kept as a record. */
    private fun isBlockedRow(db: SQLiteDatabase, number: String): Boolean =
        db.rawQuery("SELECT blocked FROM contacts WHERE number = ?", arrayOf(number)).use { c -> c.moveToFirst() && c.getInt(0) != 0 }

    /** Unblocks (or blocks) the contact row [number], keeping everything else about it. */
    fun setBlocked(number: String, blocked: Boolean) {
        writableDatabase.update("contacts", ContentValues().apply { put("blocked", if (blocked) 1 else 0) }, "number = ?", arrayOf(number))
    }

    /** Records [hash] (an envelope's SHA-256, hex) as the newest envelope [number] sent: what a report about them names. */
    fun noteEnvelope(number: String, hash: String) {
        writableDatabase.update("contacts", ContentValues().apply { put("last_envelope", hash) }, "number = ?", arrayOf(number))
    }

    /** The hash of the newest envelope [number] sent since this was kept, or null. */
    fun lastEnvelope(number: String): String? =
        readableDatabase.rawQuery("SELECT last_envelope FROM contacts WHERE number = ?", arrayOf(number)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }

    // ── Blocked identities ───────────────────────────────────────────────

    /** Everything on the blocked list, most recent first. */
    fun blockedKeys(): List<ContactGate.Blocked> =
        readableDatabase.query("blocked_keys", null, null, null, null, null, "ts DESC, id DESC").use { c ->
            val out = ArrayList<ContactGate.Blocked>()
            while (c.moveToNext()) out += readBlocked(c)
            out
        }

    /** Puts an identity on the blocked list; returns its row id. */
    fun addBlocked(ed25519: String, curve25519: String, number: String, relay: String?, name: String, ts: Long): Long {
        val values = ContentValues().apply {
            put("ed25519", ed25519)
            put("curve25519", curve25519)
            put("number", number)
            if (relay != null) put("relay", relay) else putNull("relay")
            put("name", name)
            put("ts", ts)
        }
        return writableDatabase.insertOrThrow("blocked_keys", null, values)
    }

    /** Takes entry [id] off the blocked list; returns what it was, or null when there is no such entry. */
    fun removeBlocked(id: Long): ContactGate.Blocked? {
        val db = beginWrite()
        try {
            val entry = db.query("blocked_keys", null, "id = ?", arrayOf(id.toString()), null, null, null).use { c ->
                if (c.moveToFirst()) readBlocked(c) else null
            } ?: return null
            db.delete("blocked_keys", "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
            return entry
        } finally {
            endWrite(db)
        }
    }

    private fun readBlocked(c: Cursor) = ContactGate.Blocked(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        ed25519 = c.getString(c.getColumnIndexOrThrow("ed25519")),
        curve25519 = c.getString(c.getColumnIndexOrThrow("curve25519")),
        number = c.getString(c.getColumnIndexOrThrow("number")),
        relay = c.getColumnIndexOrThrow("relay").let { i -> if (c.isNull(i)) null else c.getString(i) },
        name = c.getString(c.getColumnIndexOrThrow("name")),
        ts = c.getLong(c.getColumnIndexOrThrow("ts"))
    )

    /** Deletes everything about [number]; returns the ids of its media messages so their files can go too. */
    fun deleteContact(number: String): List<String> {
        val media = mediaIds(number)
        val db = beginWrite()
        try {
            db.delete("receipts", "peer = ?", arrayOf(number))
            for (id in media) db.delete("media_chunks", "id = ?", arrayOf(id))
            db.delete("messages", "peer = ?", arrayOf(number))
            db.delete("transactions", "peer = ?", arrayOf(number))
            db.delete("quarantine", "peer = ?", arrayOf(number))
            db.delete("prekeys", "number = ?", arrayOf(number))
            db.delete("move_notices", "peer = ?", arrayOf(number))
            db.delete("passes", "number = ?", arrayOf(number))
            db.delete("pass_notices", "peer = ?", arrayOf(number))
            db.delete("contacts", "number = ?", arrayOf(number))
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
        return media
    }

    // ── Moving between relays ────────────────────────────────────────────

    /**
     * The contact numbered [old] moved to [new] on [relay] (null for this
     * phone's own relay). Everything kept under their number follows them: the
     * conversation, receipts owed, coin transfers, held payloads, their sealing
     * prekey, the conversation's timer, a move notice still owed to them, and
     * their places in groups (matched by [ed25519], so someone else with the
     * same number in a group is left alone). [ts] is when they moved. Returns
     * false, changing nothing, when [new] is already another contact's number.
     */
    fun renumberContact(old: String, new: String, relay: String?, ed25519: String, ts: Long): Boolean {
        val db = beginWrite()
        try {
            val values = ContentValues().apply {
                put("number", new)
                if (relay != null) put("relay", relay) else putNull("relay")
                put("moved_ts", ts)
            }
            if (new != old) {
                val taken = db.rawQuery("SELECT 1 FROM contacts WHERE number = ?", arrayOf(new)).use { it.moveToFirst() }
                if (taken) return false
                if (db.update("contacts", values, "number = ?", arrayOf(old)) == 0) return false
                for ((table, column) in listOf("messages" to "peer", "receipts" to "peer", "transactions" to "peer", "quarantine" to "peer", "prekeys" to "number", "timers" to "peer", "move_notices" to "peer", "passes" to "number", "pass_notices" to "peer")) {
                    db.execSQL("UPDATE OR IGNORE $table SET $column = ? WHERE $column = ?", arrayOf(new, old))
                    db.delete(table, "$column = ?", arrayOf(old))
                }
                // Their places in groups, and what those groups say they did.
                val gids = db.rawQuery(
                    "SELECT gid FROM group_members WHERE number = ? AND (ed25519 = ? OR ed25519 = '')", arrayOf(old, ed25519)
                ).use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
                for (gid in gids) {
                    db.execSQL("UPDATE OR IGNORE group_members SET number = ?, ed25519 = ? WHERE gid = ? AND number = ?", arrayOf(new, ed25519, gid, old))
                    db.delete("group_members", "gid = ? AND number = ?", arrayOf(gid, old))
                    db.execSQL("UPDATE group_members SET added_by = ? WHERE gid = ? AND added_by = ?", arrayOf(new, gid, old))
                    db.execSQL("UPDATE groups SET created_by = ? WHERE id = ? AND created_by = ?", arrayOf(new, gid, old))
                    db.execSQL("UPDATE messages SET sender = ? WHERE gid = ? AND sender = ?", arrayOf(new, gid, old))
                    db.execSQL("UPDATE shared_threats SET from_number = ? WHERE gid = ? AND from_number = ?", arrayOf(new, gid, old))
                }
            } else {
                if (db.update("contacts", values, "number = ?", arrayOf(old)) == 0) return false
            }
            db.setTransactionSuccessful()
            return true
        } finally {
            endWrite(db)
        }
    }

    /**
     * This phone moved from the relay at [oldOrigin], where it was [oldNumber],
     * to [newOrigin] as [newNumber]. In one transaction: contacts who were on
     * the old relay are now on another one, those on the new relay are on this
     * phone's, this phone's own places in its groups take the new number, and
     * every contact is owed a notice of the move.
     */
    fun moveSelf(oldNumber: String, newNumber: String, oldOrigin: String, newOrigin: String) {
        val db = beginWrite()
        try {
            if (oldOrigin != newOrigin) {
                db.execSQL("UPDATE contacts SET relay = ? WHERE relay IS NULL", arrayOf(oldOrigin))
                db.execSQL("UPDATE contacts SET relay = NULL WHERE relay = ?", arrayOf(newOrigin))
                // The blocked list names relays the same way (null: this phone's own), so a
                // number blocked on the old relay stays blocked there, and the same digits
                // on the new one are not.
                db.execSQL("UPDATE blocked_keys SET relay = ? WHERE relay IS NULL", arrayOf(oldOrigin))
                db.execSQL("UPDATE blocked_keys SET relay = NULL WHERE relay = ?", arrayOf(newOrigin))
            }
            if (oldNumber != newNumber) {
                db.execSQL("UPDATE OR IGNORE group_members SET number = ? WHERE number = ?", arrayOf(newNumber, oldNumber))
                db.execSQL("UPDATE group_members SET added_by = ? WHERE added_by = ?", arrayOf(newNumber, oldNumber))
                db.execSQL("UPDATE groups SET created_by = ? WHERE created_by = ?", arrayOf(newNumber, oldNumber))
                db.execSQL("UPDATE shared_threats SET from_number = ? WHERE from_number = ?", arrayOf(newNumber, oldNumber))
            }
            // Blocked numbers and message requests are not told where this phone went.
            db.execSQL("INSERT OR IGNORE INTO move_notices (peer) SELECT number FROM contacts WHERE $ACTIVE")
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    /** When the contact numbered [number] last moved relays, as they dated it; 0 if never. */
    fun movedTs(number: String): Long =
        readableDatabase.rawQuery("SELECT moved_ts FROM contacts WHERE number = ?", arrayOf(number)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    /** The contacts still owed a notice that this phone moved. */
    fun moveNotices(): List<String> =
        readableDatabase.rawQuery("SELECT peer FROM move_notices", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
        }

    fun clearMoveNotice(peer: String) {
        val db = beginWrite()
        try {
            db.delete("move_notices", "peer = ?", arrayOf(peer))
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    // ── Passes ───────────────────────────────────────────────────────────

    /** The key [number] makes passes with, as they last gave it; null when they have not (or are on an app from before passes). */
    fun pass(number: String): ByteArray? =
        readableDatabase.query("passes", arrayOf("key"), "number = ?", arrayOf(number), null, null, null).use { c ->
            if (!c.moveToFirst()) null else runCatching { java.util.Base64.getDecoder().decode(c.getString(0)) }.getOrNull()?.takeIf { it.size == 32 }
        }

    /** Every contact's pass key as they last gave it: number → (key, base64; when they made it). For a recovery file. */
    fun passes(): Map<String, Pair<String, Long>> =
        readableDatabase.rawQuery("SELECT number, key, created FROM passes", null).use { c ->
            val out = HashMap<String, Pair<String, Long>>()
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1) to c.getLong(2)
            out
        }

    /** Keeps [key] (made at [created]) as [number]'s pass key unless a newer one is held; returns whether it was kept. */
    fun setPass(number: String, key: ByteArray, created: Long): Boolean {
        val db = beginWrite()
        try {
            val held = db.rawQuery("SELECT created FROM passes WHERE number = ?", arrayOf(number)).use { if (it.moveToFirst()) it.getLong(0) else null }
            if (held != null && held >= created) return false
            val values = ContentValues().apply {
                put("number", number)
                put("key", java.util.Base64.getEncoder().encodeToString(key))
                put("created", created)
            }
            db.insertWithOnConflict("passes", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return true
        } finally {
            endWrite(db)
        }
    }

    /** Every contact is owed this phone's new pass; a blocked number or a message request is not. */
    fun owePassToAll() {
        val db = beginWrite()
        try {
            db.execSQL("INSERT OR IGNORE INTO pass_notices (peer) SELECT number FROM contacts WHERE $ACTIVE")
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    /** [peer] is owed this phone's pass: a request just accepted, or a contact just unblocked. */
    fun owePass(peer: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO pass_notices (peer) VALUES (?)", arrayOf(peer))
    }

    /** The contacts still owed this phone's current pass. */
    fun passNotices(): List<String> =
        readableDatabase.rawQuery("SELECT peer FROM pass_notices", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
        }

    fun clearPassNotice(peer: String) {
        val db = beginWrite()
        try {
            db.delete("pass_notices", "peer = ?", arrayOf(peer))
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    // ── Sealing prekeys ──────────────────────────────────────────────────

    /** [number]'s sealing prekey as last fetched, or null when none is known. */
    fun prekey(number: String): SealingPrekey? =
        readableDatabase.query("prekeys", arrayOf("key", "created", "signature"), "number = ?", arrayOf(number), null, null, null).use { c ->
            if (!c.moveToFirst()) null else SealingPrekey(c.getString(0), c.getLong(1), c.getString(2))
        }

    /**
     * Keeps [prekey] as [number]'s when it is newer than the one held; returns
     * whether it was. The caller has checked its signature.
     */
    fun setPrekey(number: String, prekey: SealingPrekey): Boolean {
        val held = prekey(number)
        if (held != null && held.createdMs >= prekey.createdMs) return false
        val values = ContentValues().apply {
            put("number", number)
            put("key", prekey.key)
            put("created", prekey.createdMs)
            put("signature", prekey.signature)
        }
        writableDatabase.insertWithOnConflict("prekeys", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    // ── Messages ─────────────────────────────────────────────────────────

    /**
     * Stores a message; a second copy of the same id is ignored. With [gid] it is
     * a group message: its row belongs to the group conversation (peer is the
     * group id, whatever [m.peer] says), and [ChatMessage.sender] names the member.
     */
    fun insertMessage(m: ChatMessage, gid: String? = null) {
        val values = ContentValues().apply {
            put("id", m.id)
            put("peer", gid ?: m.peer)
            put("direction", m.direction.name)
            put("body_enc", KeystoreBox.encryptString(m.body))
            put("ts", m.ts)
            put("status", m.status)
            put("read", if (m.read) 1 else 0)
            put("error", m.error)
            put("kind", m.kind)
            put("gid", gid)
            put("sender", m.sender)
            put("ttl", m.ttl)
            // An outbound message's clock starts now; an inbound one's when it is read.
            val expires = m.expiresAt ?: if (m.ttl > 0 && (m.direction == Direction.OUT || m.read)) System.currentTimeMillis() + m.ttl * 1000L else null
            if (expires != null) put("expires_at", expires) else putNull("expires_at")
        }
        writableDatabase.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** Stores a message in group [gid]'s conversation; see [insertMessage]. */
    fun insertGroupMessage(gid: String, m: ChatMessage) = insertMessage(m, gid)

    fun hasMessage(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM messages WHERE id = ?", arrayOf(id)).use { it.moveToFirst() }

    fun message(id: String): ChatMessage? =
        readableDatabase.query("messages", null, "id = ?", arrayOf(id), null, null, null).use { c ->
            if (c.moveToFirst()) readMessage(c) else null
        }

    /** Ids of the media messages with [peer] (or everyone, when null), whose files live in [CommsMedia]. */
    fun mediaIds(peer: String? = null): List<String> =
        readableDatabase.rawQuery(
            "SELECT id FROM messages WHERE kind = ?" + (if (peer != null) " AND peer = ?" else ""),
            if (peer != null) arrayOf(KIND_MEDIA, peer) else arrayOf(KIND_MEDIA)
        ).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }

    /** Whether the inbound message [id] has been read; null when there is no such message. */
    /** Replaces the text of message [id]. */
    fun setMessageBody(id: String, body: String) {
        writableDatabase.update("messages", ContentValues().apply { put("body_enc", KeystoreBox.encryptString(body)) }, "id = ?", arrayOf(id))
    }

    /** Whether message [id] is here, but not as one received from [peer] in their conversation. */
    fun belongsElsewhere(id: String, peer: String): Boolean =
        readableDatabase.rawQuery("SELECT peer, direction FROM messages WHERE id = ?", arrayOf(id)).use { c ->
            c.moveToFirst() && (c.getString(0) != peer || c.getString(1) != Direction.IN.name)
        }

    fun isRead(id: String): Boolean? =
        readableDatabase.rawQuery("SELECT read FROM messages WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.getInt(0) != 0 else null
        }

    /** A message's status and error, without decrypting its body. */
    fun statusOf(id: String): Pair<String, String?>? =
        readableDatabase.rawQuery("SELECT status, error FROM messages WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.getString(0) to (if (c.isNull(1)) null else c.getString(1)) else null
        }

    fun setStatus(id: String, status: String, error: String? = null) {
        val values = ContentValues().apply { put("status", status); put("error", error) }
        writableDatabase.update("messages", values, "id = ?", arrayOf(id))
    }

    /**
     * Marks a message the relay took as "sent", unless the recipient's receipt
     * got here first and already moved it further. A photo takes many envelopes
     * and seconds to go, so its "delivered" can easily arrive before the last
     * chunk is confirmed; it must not be pulled back to "sent".
     */
    /** A message of ours to [peer] that the relay will never take (too large, say): failed for good, with a RETRY in the bubble. */
    fun markFailed(peer: String, id: String, error: String? = null) {
        writableDatabase.execSQL(
            "UPDATE messages SET status = 'failed', error = ? WHERE peer = ? AND id = ? AND direction = 'OUT'",
            arrayOf(error, peer, id)
        )
    }

    /**
     * Inbound photos and videos announced before [olderThan] whose chunks never
     * all came are marked failed, so the bubble stops saying "receiving"; their
     * chunks go too. Returns how many.
     */
    fun expireStaleMedia(olderThan: Long): Int {
        val db = beginWrite()
        try {
            val ids = db.rawQuery(
                "SELECT id FROM messages WHERE kind = ? AND direction = 'IN' AND status = ? AND ts < ?",
                arrayOf(KIND_MEDIA, STATUS_RECEIVING, olderThan.toString())
            ).use { c ->
                val out = ArrayList<String>()
                while (c.moveToNext()) out += c.getString(0)
                out
            }
            for (id in ids) {
                db.execSQL("UPDATE messages SET status = 'failed', error = ? WHERE id = ?", arrayOf("The file never arrived in full", id))
                db.delete("media_chunks", "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
            return ids.size
        } finally {
            endWrite(db)
        }
    }

    fun markSentIfQueued(id: String) {
        val values = ContentValues().apply { put("status", "sent"); putNull("error") }
        writableDatabase.update("messages", values, "id = ? AND status = 'queued'", arrayOf(id))
    }

    /**
     * Advances the status of our messages to [peer], never backwards (a late
     * "delivered" after "read"). Only messages sent to that contact can be
     * receipted by them; nothing is decrypted.
     *
     * Messages whose status says what they are (a voicemail, a payment) are
     * left alone: an unknown status used to rank below everything, so the first
     * receipt for a voicemail overwrote "voicemail" with "delivered", and the
     * sender's bubble turned into the recording's base64 as text.
     */
    fun advanceStatus(peer: String, ids: List<String>, status: String) {
        if (ids.isEmpty()) return
        val rank = mapOf("queued" to 0, "sent" to 1, "delivered" to 2, "read" to 3)
        val target = rank[status] ?: return
        val db = beginWrite()
        try {
            for (id in ids) {
                val current = db.rawQuery("SELECT status FROM messages WHERE id = ? AND peer = ? AND direction = 'OUT'", arrayOf(id, peer)).use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: continue
                val currentRank = rank[current] ?: continue
                if (currentRank < target) {
                    db.update("messages", ContentValues().apply { put("status", status) }, "id = ?", arrayOf(id))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    fun messages(peer: String): List<ChatMessage> =
        readableDatabase.query("messages", null, "peer = ? AND ${alive()}", arrayOf(peer), null, null, "ts ASC").use { c ->
            val out = ArrayList<ChatMessage>()
            while (c.moveToNext()) readMessage(c)?.let { out += it }
            out
        }

    /**
     * Puts messages to [peer] that the relay took but [peer] never confirmed
     * back in the send queue; returns how many. Used when [peer] reports it
     * could not read something from this phone: whatever that was is gone from
     * the relay, and resending is safe because the receiver drops a message
     * id it already has.
     */
    fun requeueUndelivered(peer: String, sinceTs: Long): Int {
        val values = ContentValues().apply { put("status", "queued"); putNull("error") }
        return writableDatabase.update(
            "messages", values,
            "peer = ? AND direction = 'OUT' AND status = 'sent' AND ts > ?", arrayOf(peer, sinceTs.toString())
        )
    }

    /** Outbound messages still waiting to be sent, oldest first. */
    fun queued(): List<ChatMessage> =
        readableDatabase.query("messages", null, "direction = 'OUT' AND status = 'queued' AND ${alive()}", null, null, null, "ts ASC").use { c ->
            val out = ArrayList<ChatMessage>()
            while (c.moveToNext()) readMessage(c)?.let { out += it }
            out
        }

    fun threads(): List<ChatThread> = threadsOf(contacts())

    /** The message requests' conversations, most recent first. */
    fun requestThreads(): List<ChatThread> = threadsOf(requestContacts())

    private fun threadsOf(contacts: List<Contact>): List<ChatThread> {
        val db = readableDatabase
        return contacts.map { contact ->
            val last = db.query("messages", null, "peer = ? AND ${alive()}", arrayOf(contact.number), null, null, "ts DESC", "1").use { c ->
                if (c.moveToFirst()) readMessage(c) else null
            }
            val unread = db.rawQuery(
                "SELECT COUNT(*) FROM messages WHERE peer = ? AND direction = 'IN' AND read = 0 AND ${alive()}", arrayOf(contact.number)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            ChatThread(contact, last, unread)
        }.sortedByDescending { it.lastMessage?.ts ?: it.contact.addedTs }
    }

    /**
     * Marks a conversation read and returns the ids that were unread, for read
     * receipts. Only those ids are updated, so a message arriving in between is
     * neither marked read unseen nor left out of the receipt.
     */
    fun markRead(peer: String): List<String> {
        val db = beginWrite()
        try {
            // A photo still arriving is neither shown nor receipted yet; it is read once it is whole.
            val ids = db.rawQuery(
                "SELECT id FROM messages WHERE peer = ? AND direction = 'IN' AND read = 0 AND status != ? AND status != ? AND status != ?",
                arrayOf(peer, STATUS_CALL, STATUS_RECEIVING, STATUS_SYSTEM)
            ).use { c ->
                val out = ArrayList<String>()
                while (c.moveToNext()) out += c.getString(0)
                out
            }
            for (id in ids) db.execSQL("UPDATE messages SET read = 1 WHERE id = ?", arrayOf(id))
            // Missed-call entries and this phone's own notes are read too, but are not messages to receipt.
            db.execSQL("UPDATE messages SET read = 1 WHERE peer = ? AND direction = 'IN' AND read = 0 AND status != ?", arrayOf(peer, STATUS_RECEIVING))
            // Opening a blocked record starts no clock; one blocked before
            // records were kept whole loses its timers now.
            if (isBlockedRow(db, peer)) keepAsRecord(db, peer) else startClocks(db, "peer = ?", peer)
            db.setTransactionSuccessful()
            return ids
        } finally {
            endWrite(db)
        }
    }

    /** The newest unread inbound messages from [peer], for the notification; only these are decrypted. */
    fun unreadInbound(peer: String, limit: Int): List<ChatMessage> =
        readableDatabase.query(
            "messages", null, "peer = ? AND direction = 'IN' AND read = 0 AND ${alive()}", arrayOf(peer), null, null, "ts DESC", limit.toString()
        ).use { c ->
            val out = ArrayList<ChatMessage>()
            while (c.moveToNext()) readMessage(c)?.let { out += it }
            out.reversed()
        }

    /**
     * Unread messages, for the badge: not those of message requests, which
     * have a list of their own, nor anything from a blocked number.
     */
    fun unreadCount(): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE direction = 'IN' AND read = 0 AND ${alive()} " +
                "AND peer NOT IN (SELECT number FROM contacts WHERE blocked = 1 OR request = 1) AND ${notFromBlockedMember()}",
            null
        ).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    // ── Organisation groups ──────────────────────────────────────────────

    /**
     * Inserts or updates a group (name and role); its members and its roster
     * numbers are kept as they are, which only [setRoster] and
     * [noteRosterSeen] change.
     */
    fun insertGroup(group: Group) {
        writableDatabase.execSQL(
            "INSERT INTO groups (id, name, created_by, created_ts, my_role) VALUES (?, ?, ?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET name = excluded.name, created_by = excluded.created_by, " +
                "created_ts = excluded.created_ts, my_role = excluded.my_role",
            arrayOf<Any>(group.id, group.name, group.createdBy, group.createdTs, group.myRole.name)
        )
    }

    /** Sets group [gid]'s roster number and the newest roster number heard of in it ([RosterSync]). */
    fun setRoster(gid: String, version: Long, seen: Long) {
        writableDatabase.update(
            "groups", ContentValues().apply { put("roster_version", version); put("roster_seen", seen) }, "id = ?", arrayOf(gid)
        )
    }

    /** Raises the newest roster number heard of in [gid] to [rv]; never lowers it. */
    fun noteRosterSeen(gid: String, rv: Long) {
        writableDatabase.execSQL("UPDATE groups SET roster_seen = MAX(roster_seen, ?) WHERE id = ?", arrayOf<Any>(rv, gid))
    }

    /** Raises the newest roster number member [number] of [gid] is known to be in to [rv]; never lowers it. */
    fun noteMemberVersion(gid: String, number: String, rv: Long) {
        writableDatabase.execSQL("UPDATE group_members SET rv = MAX(rv, ?) WHERE gid = ? AND number = ?", arrayOf<Any>(rv, gid, number))
    }

    fun groups(): List<Group> =
        readableDatabase.query("groups", null, null, null, null, null, "name COLLATE NOCASE ASC").use { c ->
            val out = ArrayList<Group>()
            while (c.moveToNext()) out += readGroup(c)
            out
        }

    fun group(id: String): Group? =
        readableDatabase.query("groups", null, "id = ?", arrayOf(id), null, null, null).use { c ->
            if (c.moveToFirst()) readGroup(c) else null
        }

    /**
     * Deletes the group, its roster, its conversation, the threats shared in
     * it and what its outbox still owed anyone; returns the ids of its media
     * messages.
     */
    fun deleteGroup(id: String): List<String> {
        val media = mediaIds(id)
        val db = beginWrite()
        try {
            for (m in media) db.delete("media_chunks", "id = ?", arrayOf(m))
            db.delete("messages", "gid = ? OR peer = ?", arrayOf(id, id))
            db.delete("shared_threats", "gid = ?", arrayOf(id))
            db.delete("group_outbox", "gid = ?", arrayOf(id))
            db.delete("group_members", "gid = ?", arrayOf(id))
            db.delete("groups", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
        return media
    }

    fun setGroupRole(gid: String, myRole: OrgRole) {
        writableDatabase.update("groups", ContentValues().apply { put("my_role", myRole.name) }, "id = ?", arrayOf(gid))
    }

    /**
     * Inserts or updates a member; the same number in the same group is one
     * row. The roster number they are known to be in only rises, while their
     * key stays the same: a member under another key is someone else.
     */
    fun insertGroupMember(member: GroupMember) {
        writableDatabase.execSQL(
            "INSERT INTO group_members (gid, number, name, role, ed25519, added_by, added_ts, rv) VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(gid, number) DO UPDATE SET name = excluded.name, role = excluded.role, ed25519 = excluded.ed25519, " +
                "added_by = excluded.added_by, added_ts = excluded.added_ts, " +
                "rv = CASE WHEN group_members.ed25519 = excluded.ed25519 THEN MAX(group_members.rv, excluded.rv) ELSE excluded.rv END",
            arrayOf<Any>(member.gid, member.number, member.name, member.role.name, member.ed25519, member.addedBy, member.addedTs, member.rv)
        )
    }

    fun groupMembers(gid: String): List<GroupMember> =
        readableDatabase.query("group_members", null, "gid = ?", arrayOf(gid), null, null, "role ASC, name COLLATE NOCASE ASC").use { c ->
            val out = ArrayList<GroupMember>()
            while (c.moveToNext()) out += readGroupMember(c)
            out
        }

    fun groupMember(gid: String, number: String): GroupMember? =
        readableDatabase.query("group_members", null, "gid = ? AND number = ?", arrayOf(gid, number), null, null, null).use { c ->
            if (c.moveToFirst()) readGroupMember(c) else null
        }

    fun removeGroupMember(gid: String, number: String) {
        writableDatabase.delete("group_members", "gid = ? AND number = ?", arrayOf(gid, number))
    }

    /** Records a shared threat; a second copy of the same id (a re-sent envelope) is ignored. */
    fun insertSharedThreat(threat: SharedThreat) {
        val values = ContentValues().apply {
            put("id", threat.id)
            put("gid", threat.gid)
            put("from_number", threat.fromNumber)
            put("from_name", threat.fromName)
            put("ts", threat.ts)
            put("kind", threat.kind)
            put("severity", threat.severity)
            put("lat", threat.lat)
            put("lon", threat.lon)
            put("title", threat.title)
            put("detail", threat.detail)
            put("expires_at", threat.expiresAt)
        }
        writableDatabase.insertWithOnConflict("shared_threats", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun hasSharedThreat(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM shared_threats WHERE id = ?", arrayOf(id)).use { it.moveToFirst() }

    /** Threats shared in [gid] (or in every group, when null), newest first. */
    fun sharedThreats(gid: String? = null): List<SharedThreat> =
        readableDatabase.query(
            "shared_threats", null, if (gid != null) "gid = ?" else null, if (gid != null) arrayOf(gid) else null,
            null, null, "ts DESC"
        ).use { c ->
            val out = ArrayList<SharedThreat>()
            while (c.moveToNext()) out += readSharedThreat(c)
            out
        }

    /** Forgets threats whose time is up; returns how many. */
    fun expireSharedThreats(now: Long): Int =
        writableDatabase.compileStatement("DELETE FROM shared_threats WHERE expires_at < ?").use { s ->
            s.bindLong(1, now)
            s.executeUpdateDelete()
        }

    /** The newest [limit] messages in group [gid]'s conversation, newest first; none from a blocked member. */
    fun groupMessages(gid: String, limit: Int = 100): List<ChatMessage> =
        readableDatabase.query("messages", null, "gid = ? AND ${alive()} AND ${notFromBlockedMember()}", arrayOf(gid), null, null, "ts DESC", limit.toString()).use { c ->
            val out = ArrayList<ChatMessage>()
            while (c.moveToNext()) readMessage(c)?.let { out += it }
            out
        }

    /** Marks a group conversation read; group messages are not receipted, so nothing is returned. */
    fun markGroupRead(gid: String) {
        val db = writableDatabase
        db.execSQL("UPDATE messages SET read = 1 WHERE gid = ? AND direction = 'IN' AND read = 0", arrayOf(gid))
        startClocks(db, "gid = ?", gid)
    }

    /** Starts the clock of every read disappearing message in one conversation that has not started yet. */
    private fun startClocks(db: SQLiteDatabase, where: String, arg: String) {
        db.execSQL(
            "UPDATE messages SET expires_at = ? + ttl * 1000 WHERE $where AND ttl > 0 AND expires_at IS NULL AND read = 1",
            arrayOf<Any>(System.currentTimeMillis(), arg)
        )
    }

    // ── Disappearing messages ────────────────────────────────────────────

    /** The disappearing-messages timer of a conversation (a contact's number or a group id), in seconds; 0 when off. */
    fun timer(peer: String): Int =
        readableDatabase.rawQuery("SELECT ttl FROM timers WHERE peer = ?", arrayOf(peer)).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** Every conversation's timer: conversation → (seconds, when it was set). For a recovery file. */
    fun timers(): Map<String, Pair<Int, Long>> =
        readableDatabase.rawQuery("SELECT peer, ttl, ts FROM timers", null).use { c ->
            val out = HashMap<String, Pair<Int, Long>>()
            while (c.moveToNext()) out[c.getString(0)] = c.getInt(1) to c.getLong(2)
            out
        }

    /**
     * Sets a conversation's timer, as changed at [ts]. A change older than the
     * one already recorded is ignored (two phones changing it at once settle on
     * the later). Returns true when it changed anything.
     */
    fun setTimer(peer: String, ttl: Int, ts: Long): Boolean {
        val db = beginWrite()
        try {
            // A change stored with a time still ahead (dated so by a relay before
            // times were bounded) counts as made now, so it cannot outlast the
            // changes made after it.
            val now = System.currentTimeMillis() + 60_000L
            val current = db.rawQuery("SELECT ttl, ts FROM timers WHERE peer = ?", arrayOf(peer)).use { c ->
                if (c.moveToFirst()) c.getInt(0) to minOf(c.getLong(1), now) else null
            }
            if (current != null && (current.second > ts || (current.second == ts && current.first == ttl))) return false
            if (current == null && ttl == 0) return false
            db.insertWithOnConflict("timers", null, ContentValues().apply { put("peer", peer); put("ttl", ttl); put("ts", ts) }, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return current?.first != ttl
        } finally {
            endWrite(db)
        }
    }

    /**
     * Deletes every message whose time is up, with the chunks of any half-arrived
     * file, and returns them (id, conversation, kind) so their files and
     * notifications can go too.
     */
    fun expireMessages(now: Long): List<Triple<String, String, String>> {
        val db = beginWrite()
        try {
            val gone = db.rawQuery(
                "SELECT id, peer, kind FROM messages WHERE expires_at IS NOT NULL AND expires_at <= ?", arrayOf(now.toString())
            ).use { c ->
                val out = ArrayList<Triple<String, String, String>>()
                while (c.moveToNext()) out += Triple(c.getString(0), c.getString(1), if (c.isNull(2)) KIND_TEXT else c.getString(2))
                out
            }
            for ((id, _, _) in gone) {
                db.delete("messages", "id = ?", arrayOf(id))
                db.delete("media_chunks", "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
            return gone
        } finally {
            endWrite(db)
        }
    }

    /** When the next message is due to go, or null when none is counting down. */
    fun nextExpiry(): Long? =
        readableDatabase.rawQuery("SELECT MIN(expires_at) FROM messages WHERE expires_at IS NOT NULL", null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }

    fun groupUnread(gid: String): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE gid = ? AND direction = 'IN' AND read = 0 AND ${alive()} AND ${notFromBlockedMember()}", arrayOf(gid)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** The newest unread inbound messages in group [gid], oldest first, for the notification. */
    fun unreadGroupInbound(gid: String, limit: Int): List<ChatMessage> =
        readableDatabase.query(
            "messages", null, "gid = ? AND direction = 'IN' AND read = 0 AND ${alive()} AND ${notFromBlockedMember()}", arrayOf(gid), null, null, "ts DESC", limit.toString()
        ).use { c ->
            val out = ArrayList<ChatMessage>()
            while (c.moveToNext()) readMessage(c)?.let { out += it }
            out.reversed()
        }

    private fun readGroup(c: Cursor) = Group(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        createdBy = c.getString(c.getColumnIndexOrThrow("created_by")),
        createdTs = c.getLong(c.getColumnIndexOrThrow("created_ts")),
        myRole = runCatching { OrgRole.valueOf(c.getString(c.getColumnIndexOrThrow("my_role"))) }.getOrDefault(OrgRole.MEMBER),
        rosterVersion = c.getColumnIndex("roster_version").let { i -> if (i >= 0) c.getLong(i) else 0L },
        rosterSeen = c.getColumnIndex("roster_seen").let { i -> if (i >= 0) c.getLong(i) else 0L }
    )

    private fun readGroupMember(c: Cursor) = GroupMember(
        gid = c.getString(c.getColumnIndexOrThrow("gid")),
        number = c.getString(c.getColumnIndexOrThrow("number")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        role = runCatching { OrgRole.valueOf(c.getString(c.getColumnIndexOrThrow("role"))) }.getOrDefault(OrgRole.MEMBER),
        ed25519 = c.getString(c.getColumnIndexOrThrow("ed25519")),
        addedBy = c.getString(c.getColumnIndexOrThrow("added_by")),
        addedTs = c.getLong(c.getColumnIndexOrThrow("added_ts")),
        rv = c.getColumnIndex("rv").let { i -> if (i >= 0) c.getLong(i) else 0L }
    )

    // ── Group outbox ─────────────────────────────────────────────────────

    /**
     * Adds [rows] to the group outbox in one transaction; a row already there
     * (the same payload for the same member) is left as it is. Each payload
     * is encrypted like a message body, once for all the members it goes to:
     * rows with one id carry one payload.
     */
    fun insertOutbox(rows: List<GroupOutbox.Row>) {
        if (rows.isEmpty()) return
        val sealed = HashMap<String, ByteArray>()
        val db = beginWrite()
        try {
            for (r in rows) {
                val values = ContentValues().apply {
                    put("id", r.id)
                    put("recipient", r.recipient)
                    put("gid", r.gid)
                    put("batch", r.batch)
                    put("kind", r.kind.wire)
                    put("recipient_ed", r.recipientEd)
                    put("payload_enc", sealed.getOrPut(r.id) { KeystoreBox.encryptString(r.payload) })
                    put("created", r.created)
                    put("deadline", r.deadline)
                    put("status", r.status.wire)
                    put("mesh", if (r.mesh) 1 else 0)
                    put("attempts", r.attempts)
                    put("tried_at", r.triedAt)
                    put("error", r.error)
                }
                db.insertWithOnConflict("group_outbox", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    /**
     * The rows of the group outbox of [kinds] (every kind when null), in the
     * order they were made. A row whose payload can no longer be decrypted
     * comes back with an empty one, so the outbox fails it rather than keeping
     * it for ever.
     */
    fun outbox(kinds: Collection<GroupOutbox.Kind>? = null): List<GroupOutbox.Row> =
        if (kinds == null) outboxWhere(null, null)
        else if (kinds.isEmpty()) emptyList()
        else outboxWhere("kind IN (" + kinds.joinToString(",") { "?" } + ")", kinds.map { it.wire }.toTypedArray())

    /** The rows of one send ([GroupOutbox.Row.batch]). */
    fun outboxBatch(batch: String): List<GroupOutbox.Row> = outboxWhere("batch = ?", arrayOf(batch))

    /** Whether the group outbox holds any row at all. */
    fun hasOutbox(): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM group_outbox LIMIT 1", null).use { it.moveToFirst() }

    private fun outboxWhere(where: String?, args: Array<String>?): List<GroupOutbox.Row> =
        readableDatabase.rawQuery(
            "SELECT rowid AS seq, * FROM group_outbox" + (if (where != null) " WHERE $where" else "") + " ORDER BY created ASC, rowid ASC",
            args
        ).use { c ->
            val out = ArrayList<GroupOutbox.Row>()
            // Rows with one id carry one payload: decrypted once.
            val opened = HashMap<String, String>()
            while (c.moveToNext()) {
                val kind = GroupOutbox.Kind.of(c.getString(c.getColumnIndexOrThrow("kind"))) ?: continue
                val errorIdx = c.getColumnIndexOrThrow("error")
                val id = c.getString(c.getColumnIndexOrThrow("id"))
                out += GroupOutbox.Row(
                    id = id,
                    recipient = c.getString(c.getColumnIndexOrThrow("recipient")),
                    gid = c.getString(c.getColumnIndexOrThrow("gid")),
                    batch = c.getString(c.getColumnIndexOrThrow("batch")),
                    kind = kind,
                    recipientEd = c.getString(c.getColumnIndexOrThrow("recipient_ed")),
                    payload = opened.getOrPut(id) {
                        runCatching { KeystoreBox.decryptString(c.getBlob(c.getColumnIndexOrThrow("payload_enc"))) }.getOrDefault("")
                    },
                    created = c.getLong(c.getColumnIndexOrThrow("created")),
                    deadline = c.getLong(c.getColumnIndexOrThrow("deadline")),
                    status = GroupOutbox.Status.of(c.getString(c.getColumnIndexOrThrow("status"))),
                    mesh = c.getInt(c.getColumnIndexOrThrow("mesh")) != 0,
                    attempts = c.getInt(c.getColumnIndexOrThrow("attempts")),
                    triedAt = c.getLong(c.getColumnIndexOrThrow("tried_at")),
                    error = if (c.isNull(errorIdx)) null else c.getString(errorIdx),
                    seq = c.getLong(c.getColumnIndexOrThrow("seq"))
                )
            }
            out
        }

    /** Records what became of a row: its status, its mesh copy, its tries and its last error. */
    fun updateOutbox(r: GroupOutbox.Row) {
        val values = ContentValues().apply {
            put("status", r.status.wire)
            put("mesh", if (r.mesh) 1 else 0)
            put("attempts", r.attempts)
            put("tried_at", r.triedAt)
            put("error", r.error)
        }
        writableDatabase.update("group_outbox", values, "id = ? AND recipient = ?", arrayOf(r.id, r.recipient))
    }

    fun deleteOutbox(id: String, recipient: String) {
        writableDatabase.delete("group_outbox", "id = ? AND recipient = ?", arrayOf(id, recipient))
    }

    /** Deletes the rows of one send. */
    fun deleteOutboxBatch(batch: String) {
        writableDatabase.delete("group_outbox", "batch = ?", arrayOf(batch))
    }

    /** Deletes every row of [kind] that is not part of [keep]: a newer SOS takes over from the ones before it. */
    fun deleteOutboxKindExcept(kind: GroupOutbox.Kind, keep: String) {
        writableDatabase.delete("group_outbox", "kind = ? AND batch != ?", arrayOf(kind.wire, keep))
    }

    private fun readSharedThreat(c: Cursor) = SharedThreat(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        gid = c.getString(c.getColumnIndexOrThrow("gid")),
        fromNumber = c.getString(c.getColumnIndexOrThrow("from_number")),
        fromName = c.getString(c.getColumnIndexOrThrow("from_name")),
        ts = c.getLong(c.getColumnIndexOrThrow("ts")),
        kind = c.getString(c.getColumnIndexOrThrow("kind")),
        severity = c.getString(c.getColumnIndexOrThrow("severity")),
        lat = c.getDouble(c.getColumnIndexOrThrow("lat")),
        lon = c.getDouble(c.getColumnIndexOrThrow("lon")),
        title = c.getString(c.getColumnIndexOrThrow("title")),
        detail = c.getString(c.getColumnIndexOrThrow("detail")),
        expiresAt = c.getLong(c.getColumnIndexOrThrow("expires_at"))
    )

    // ── Media chunks on their way in ─────────────────────────────────────

    /** Keeps chunk [index] of media [id]; a second copy of the same chunk is ignored. */
    fun saveChunk(id: String, index: Int, data: ByteArray, ts: Long) {
        val values = ContentValues().apply {
            put("id", id)
            put("idx", index)
            put("ts", ts)
            put("data_enc", KeystoreBox.encrypt(data))
        }
        writableDatabase.insertWithOnConflict("media_chunks", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun chunkCount(id: String): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM media_chunks WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    /** Every chunk of [id] in order, or null when one is missing or unreadable. */
    fun assembleChunks(id: String, expected: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var next = 0
        readableDatabase.query("media_chunks", arrayOf("idx", "data_enc"), "id = ?", arrayOf(id), null, null, "idx ASC").use { c ->
            while (c.moveToNext()) {
                if (c.getInt(0) != next) return null
                val plain = runCatching { KeystoreBox.decrypt(c.getBlob(1)) }.getOrNull() ?: return null
                out.write(plain)
                next++
            }
        }
        return if (next == expected) out.toByteArray() else null
    }

    fun deleteChunks(id: String) {
        writableDatabase.delete("media_chunks", "id = ?", arrayOf(id))
    }

    /** Chunks of files whose header, or whose remaining chunks, never came. */
    fun purgeChunks(olderThan: Long) {
        writableDatabase.execSQL("DELETE FROM media_chunks WHERE ts < ?", arrayOf(olderThan))
    }

    /** Ids of chunk sets that have no message row yet (their header has not arrived). */
    fun orphanChunkIds(): List<String> =
        readableDatabase.rawQuery("SELECT DISTINCT id FROM media_chunks WHERE id NOT IN (SELECT id FROM messages)", null).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }

    // ── ClairixCoin ────────────────────────────────────────────────────────

    /** Records a transfer; a second copy of the same id (a re-sent payment notice) is ignored. */
    fun insertTransaction(tx: CoinTx) {
        val values = ContentValues().apply {
            put("id", tx.id)
            put("peer", tx.peer)
            put("direction", tx.direction.name)
            put("amount", tx.amount)
            put("ts", tx.ts)
            put("note", tx.note)
            put("txid", tx.txid)
        }
        writableDatabase.insertWithOnConflict("transactions", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun hasTransaction(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM transactions WHERE id = ?", arrayOf(id)).use { it.moveToFirst() }

    /** Whether a payment received under the relay's [txid] is already recorded for a notice other than [exceptId]. */
    fun countsTxid(txid: String, exceptId: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM transactions WHERE txid = ? AND direction = ? AND id <> ?",
            arrayOf(txid, Direction.IN.name, exceptId)
        ).use { it.moveToFirst() }

    /** Transfers with [peer], newest first. */
    fun transactions(peer: String, limit: Int = 50): List<CoinTx> =
        readableDatabase.query("transactions", null, "peer = ?", arrayOf(peer), null, null, "ts DESC", limit.toString()).use { c ->
            val out = ArrayList<CoinTx>()
            while (c.moveToNext()) out += readTransaction(c)
            out
        }

    /** Every transfer, newest first. */
    fun allTransactions(limit: Int = 100): List<CoinTx> =
        readableDatabase.query("transactions", null, null, null, null, null, "ts DESC", limit.toString()).use { c ->
            val out = ArrayList<CoinTx>()
            while (c.moveToNext()) out += readTransaction(c)
            out
        }

    private fun readTransaction(c: Cursor) = CoinTx(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        peer = c.getString(c.getColumnIndexOrThrow("peer")),
        direction = runCatching { Direction.valueOf(c.getString(c.getColumnIndexOrThrow("direction"))) }.getOrDefault(Direction.IN),
        amount = c.getLong(c.getColumnIndexOrThrow("amount")),
        ts = c.getLong(c.getColumnIndexOrThrow("ts")),
        note = c.getString(c.getColumnIndexOrThrow("note")),
        txid = c.getString(c.getColumnIndexOrThrow("txid"))
    )

    // ── Envelope bookkeeping ─────────────────────────────────────────────

    fun isEnvelopeSeen(key: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM seen_envelopes WHERE id = ?", arrayOf(key)).use { it.moveToFirst() }

    /** Records an envelope; false when it was already processed. [key] is a digest of its content. */
    fun markEnvelopeSeen(key: String, ts: Long): Boolean {
        val values = ContentValues().apply { put("id", key); put("ts", ts) }
        val row = writableDatabase.insertWithOnConflict("seen_envelopes", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (row != -1L) purgeSeen()
        return row != -1L
    }

    /**
     * Marks the envelope [key] seen and stages its decrypted [payload] in one
     * transaction, so a crash or an error afterwards can never leave it seen
     * but unprocessed. False when it was already seen.
     */
    fun markSeenAndStage(key: String, ts: Long, senderCurve25519: String, senderEd25519: String, payload: String): Boolean {
        val db = beginWrite()
        try {
            val seen = ContentValues().apply { put("id", key); put("ts", ts) }
            if (db.insertWithOnConflict("seen_envelopes", null, seen, SQLiteDatabase.CONFLICT_IGNORE) == -1L) return false
            val staged = ContentValues().apply {
                put("id", key)
                put("ts", ts)
                put("sender", senderCurve25519)
                put("sender_ed", senderEd25519)
                put("payload_enc", KeystoreBox.encryptString(payload))
            }
            db.insertWithOnConflict("pending_inbound", null, staged, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
        purgeSeen()
        return true
    }

    @Volatile
    private var lastSeenPurge = 0L

    /** Envelopes older than the relay keeps them (30 days) can never come back; forget them hourly. */
    private fun purgeSeen() {
        val now = System.currentTimeMillis()
        if (now - lastSeenPurge < 3_600_000L) return
        lastSeenPurge = now
        writableDatabase.execSQL("DELETE FROM seen_envelopes WHERE ts < ?", arrayOf(now - 45L * 24 * 3600_000L))
    }

    // ── Receipts owed ────────────────────────────────────────────────────

    /** Records that [peer] is owed a receipt for [ids]; "read" replaces "delivered", never the reverse. */
    fun queueReceipt(peer: String, ids: List<String>, status: String) {
        if (ids.isEmpty()) return
        val db = beginWrite()
        try {
            for (id in ids) {
                db.execSQL(
                    "INSERT INTO receipts (peer, id, status) VALUES (?, ?, ?) " +
                        "ON CONFLICT(peer, id) DO UPDATE SET status = excluded.status WHERE receipts.status != 'read'",
                    arrayOf(peer, id, status)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    fun hasPendingReceipts(): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM receipts LIMIT 1", null).use { it.moveToFirst() }

    /** Receipts owed, by contact and then status. */
    fun pendingReceipts(): Map<String, Map<String, List<String>>> {
        val out = LinkedHashMap<String, MutableMap<String, MutableList<String>>>()
        readableDatabase.rawQuery("SELECT peer, id, status FROM receipts", null).use { c ->
            while (c.moveToNext()) {
                out.getOrPut(c.getString(0)) { LinkedHashMap() }.getOrPut(c.getString(2)) { ArrayList() } += c.getString(1)
            }
        }
        return out
    }

    /** Forgets receipts that went out (or can never go); a receipt upgraded to "read" meanwhile stays. */
    fun clearReceipts(peer: String, ids: List<String>, status: String) {
        val db = beginWrite()
        try {
            for (id in ids) db.delete("receipts", "peer = ? AND id = ? AND status = ?", arrayOf(peer, id, status))
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    fun clearReceiptsFor(peer: String) {
        writableDatabase.delete("receipts", "peer = ?", arrayOf(peer))
    }

    // ── Inbound payloads awaiting sender confirmation ────────────────────

    /** A decrypted payload waiting to be acted on; [senderEd25519] signed its envelope. */
    data class PendingInbound(val id: String, val ts: Long, val senderCurve25519: String, val senderEd25519: String, val payload: String)

    fun pending(): List<PendingInbound> =
        readableDatabase.query("pending_inbound", null, null, null, null, null, "ts ASC").use { c ->
            val out = ArrayList<PendingInbound>()
            while (c.moveToNext()) {
                val payload = runCatching { KeystoreBox.decryptString(c.getBlob(c.getColumnIndexOrThrow("payload_enc"))) }
                    .getOrNull() ?: continue
                out += PendingInbound(
                    c.getString(c.getColumnIndexOrThrow("id")),
                    c.getLong(c.getColumnIndexOrThrow("ts")),
                    c.getString(c.getColumnIndexOrThrow("sender")),
                    c.getString(c.getColumnIndexOrThrow("sender_ed")),
                    payload
                )
            }
            out
        }

    fun hasPending(): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM pending_inbound LIMIT 1", null).use { it.moveToFirst() }

    fun deletePending(id: String) {
        writableDatabase.delete("pending_inbound", "id = ?", arrayOf(id))
    }

    // ── Payloads held from changed keys ──────────────────────────────────

    /** A payload from [peer]'s new keys ([curve]), held until the owner looks. */
    data class Held(val id: String, val peer: String, val curve: String, val ts: Long, val payload: String)

    /**
     * Holds [payload] from [peer]; a second copy of the same envelope is ignored.
     * At most [limit] are held per contact: past that the oldest go.
     */
    fun quarantine(id: String, peer: String, curve: String, ts: Long, payload: String, limit: Int) {
        val db = beginWrite()
        try {
            val values = ContentValues().apply {
                put("id", id)
                put("peer", peer)
                put("curve", curve)
                put("ts", ts)
                put("payload_enc", KeystoreBox.encryptString(payload))
            }
            db.insertWithOnConflict("quarantine", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            db.execSQL(
                "DELETE FROM quarantine WHERE peer = ? AND id NOT IN (SELECT id FROM quarantine WHERE peer = ? ORDER BY ts DESC, id DESC LIMIT ?)",
                arrayOf<Any>(peer, peer, limit)
            )
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    /** What is held from [peer], oldest first. */
    fun quarantined(peer: String): List<Held> =
        readableDatabase.query("quarantine", null, "peer = ?", arrayOf(peer), null, null, "ts ASC, id ASC").use { c ->
            val out = ArrayList<Held>()
            while (c.moveToNext()) {
                val payload = runCatching { KeystoreBox.decryptString(c.getBlob(c.getColumnIndexOrThrow("payload_enc"))) }.getOrNull() ?: continue
                out += Held(
                    c.getString(c.getColumnIndexOrThrow("id")),
                    c.getString(c.getColumnIndexOrThrow("peer")),
                    c.getString(c.getColumnIndexOrThrow("curve")),
                    c.getLong(c.getColumnIndexOrThrow("ts")),
                    payload
                )
            }
            out
        }

    fun quarantineCount(peer: String): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM quarantine WHERE peer = ?", arrayOf(peer)).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    fun deleteQuarantined(id: String) {
        writableDatabase.delete("quarantine", "id = ?", arrayOf(id))
    }

    fun clearQuarantine(peer: String) {
        writableDatabase.delete("quarantine", "peer = ?", arrayOf(peer))
    }

    /** Records [ed25519] as [number]'s identity key in every group roster that lists them (the owner verified it). */
    fun setMemberKey(number: String, ed25519: String) {
        writableDatabase.update("group_members", ContentValues().apply { put("ed25519", ed25519) }, "number = ?", arrayOf(number))
    }

    fun clearAll() {
        val db = beginWrite()
        try {
            db.delete("quarantine", null, null)
            db.delete("messages", null, null)
            db.delete("contacts", null, null)
            db.delete("seen_envelopes", null, null)
            db.delete("pending_inbound", null, null)
            db.delete("receipts", null, null)
            db.delete("transactions", null, null)
            db.delete("media_chunks", null, null)
            db.delete("groups", null, null)
            db.delete("group_members", null, null)
            db.delete("shared_threats", null, null)
            db.delete("timers", null, null)
            db.delete("prekeys", null, null)
            db.delete("move_notices", null, null)
            db.delete("passes", null, null)
            db.delete("pass_notices", null, null)
            db.delete("blocked_keys", null, null)
            db.delete("group_outbox", null, null)
            db.setTransactionSuccessful()
        } finally {
            endWrite(db)
        }
    }

    private fun readContact(c: Cursor) = Contact(
        number = c.getString(c.getColumnIndexOrThrow("number")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        ed25519 = c.getString(c.getColumnIndexOrThrow("ed25519")),
        curve25519 = c.getString(c.getColumnIndexOrThrow("curve25519")),
        sealing = c.getString(c.getColumnIndexOrThrow("sealing")),
        signature = c.getString(c.getColumnIndexOrThrow("signature")),
        verified = c.getInt(c.getColumnIndexOrThrow("verified")) != 0,
        keyChanged = c.getInt(c.getColumnIndexOrThrow("key_changed")) != 0,
        addedTs = c.getLong(c.getColumnIndexOrThrow("added_ts")),
        relay = c.getColumnIndex("relay").let { i -> if (i >= 0 && !c.isNull(i)) c.getString(i) else null },
        blocked = c.getColumnIndex("blocked").let { i -> i >= 0 && c.getInt(i) != 0 },
        request = c.getColumnIndex("request").let { i -> i >= 0 && c.getInt(i) != 0 }
    )

    private fun readMessage(c: Cursor): ChatMessage? {
        val body = runCatching { KeystoreBox.decryptString(c.getBlob(c.getColumnIndexOrThrow("body_enc"))) }
            .getOrElse { return null }
        val errorIdx = c.getColumnIndexOrThrow("error")
        val kindIdx = c.getColumnIndex("kind")
        val senderIdx = c.getColumnIndex("sender")
        return ChatMessage(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            peer = c.getString(c.getColumnIndexOrThrow("peer")),
            direction = runCatching { Direction.valueOf(c.getString(c.getColumnIndexOrThrow("direction"))) }.getOrDefault(Direction.IN),
            body = body,
            ts = c.getLong(c.getColumnIndexOrThrow("ts")),
            status = c.getString(c.getColumnIndexOrThrow("status")),
            read = c.getInt(c.getColumnIndexOrThrow("read")) != 0,
            error = if (c.isNull(errorIdx)) null else c.getString(errorIdx),
            kind = if (kindIdx >= 0 && !c.isNull(kindIdx)) c.getString(kindIdx) else KIND_TEXT,
            sender = if (senderIdx >= 0 && !c.isNull(senderIdx)) c.getString(senderIdx) else null,
            ttl = c.getColumnIndex("ttl").let { i -> if (i >= 0) c.getInt(i) else 0 },
            expiresAt = c.getColumnIndex("expires_at").let { i -> if (i >= 0 && !c.isNull(i)) c.getLong(i) else null }
        )
    }

    /** SQL that keeps only messages not yet past their time: an expired one is never shown, even before it is deleted. */
    private fun alive(): String = "(expires_at IS NULL OR expires_at > ${System.currentTimeMillis()})"

    /**
     * SQL that keeps out a group message from a blocked identity: one whose
     * sender has a blocked number, unless the group knows another key for that
     * number (someone else with the same number on another relay), or one from
     * a member the group knows by a blocked key, whatever number they have now.
     * Unblocking shows them again.
     */
    private fun notFromBlockedMember(): String =
        "NOT (messages.gid IS NOT NULL AND messages.sender IS NOT NULL AND EXISTS (" +
            "SELECT 1 FROM blocked_keys b LEFT JOIN group_members gm ON gm.gid = messages.gid AND gm.number = messages.sender " +
            "WHERE (b.number = messages.sender AND (gm.ed25519 IS NULL OR gm.ed25519 = '' OR gm.ed25519 = b.ed25519)) " +
            "OR (gm.ed25519 IS NOT NULL AND gm.ed25519 != '' AND gm.ed25519 = b.ed25519)))"

    private companion object {
        const val DB_VERSION = 13
        const val BUSY_TIMEOUT_MS = 10_000
        /** SQL for a row of the contacts table that is a contact: neither blocked nor a message request. */
        const val ACTIVE = "blocked = 0 AND request = 0"
    }
}
