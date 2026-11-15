/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package dev.opengarden.mac.pages

import java.io.File

/**
 * A made-up Messages database with chat.db's tables (as macOS keeps them), made with macOS's own
 * sqlite3 tool. Every name, number and text in it is invented.
 */
object ChatFixture {
    /** Messages' clock: nanoseconds since 2001. This is 5 November 2025, 13:20 UTC. */
    const val BASE = 784_041_600L * 1_000_000_000L

    fun at(seconds: Long) = BASE + seconds * 1_000_000_000L

    /** How Messages archives these texts (NSArchiver's typedstream), as macOS made them. */
    const val HALF_SIX = "040b73747265616d747970656481e803840140848484194e534d757461626c6541747472696275746564537472696e67008484124e5341747472696275746564537472696e67008484084e534f626a6563740085928484840f4e534d757461626c65537472696e67018484084e53537472696e67019584012b1d48616c6620736978206f757473696465207468652073746174696f6e3f8684026949011d928484840c4e5344696374696f6e617279009584016901928498981d5f5f6b494d4d657373616765506172744174747269627574654e616d658692848484084e534e756d626572008484074e5356616c7565009584012a848401719f00868686"
    const val CAFE = "040b73747265616d747970656481e803840140848484194e534d757461626c6541747472696275746564537472696e67008484124e5341747472696275746564537472696e67008484084e534f626a6563740085928484840f4e534d757461626c65537472696e67018484084e53537472696e67019584012b15436166c3a920f09f8e9fefb88f207469636b65747386840269490110928484840c4e5344696374696f6e617279009584016901928498981d5f5f6b494d4d657373616765506172744174747269627574654e616d658692848484084e534e756d626572008484074e5356616c7565009584012a848401719f00868686"
    const val LONG = "040b73747265616d747970656481e803840140848484194e534d757461626c6541747472696275746564537472696e67008484124e5341747472696275746564537472696e67008484084e534f626a6563740085928484840f4e534d757461626c65537472696e67018484084e53537472696e67019584012b81a40054686973206f6e65206973206c6f6e676572207468616e20612068756e6472656420616e64207477656e74792d65696768742062797465732c20736f20697473206c656e6774682074616b65732074776f20627974657320696e2074686520617263686976652c20776869636820697320686f77206c6f6e67657220746578747320617265206b65707420696e20746865204d657373616765732064617461626173652e86840269490181a400928484840c4e5344696374696f6e617279009584016901928498981d5f5f6b494d4d657373616765506172744174747269627574654e616d658692848484084e534e756d626572008484074e5356616c7565009584012a848401719f00868686"

    const val LONG_TEXT = "This one is longer than a hundred and twenty-eight bytes, so its length takes two bytes in the archive, which is how longer texts are kept in the Messages database."

    private const val SCHEMA = """
        CREATE TABLE message (ROWID INTEGER PRIMARY KEY AUTOINCREMENT, guid TEXT UNIQUE NOT NULL, text TEXT, replace INTEGER DEFAULT 0,
            service_center TEXT, handle_id INTEGER DEFAULT 0, subject TEXT, country TEXT, attributedBody BLOB, version INTEGER DEFAULT 0,
            type INTEGER DEFAULT 0, service TEXT, account TEXT, account_guid TEXT, error INTEGER DEFAULT 0, date INTEGER, date_read INTEGER,
            date_delivered INTEGER, is_delivered INTEGER DEFAULT 0, is_finished INTEGER DEFAULT 0, is_emote INTEGER DEFAULT 0,
            is_from_me INTEGER DEFAULT 0, is_empty INTEGER DEFAULT 0, is_delayed INTEGER DEFAULT 0, is_auto_reply INTEGER DEFAULT 0,
            is_prepared INTEGER DEFAULT 0, is_read INTEGER DEFAULT 0, is_system_message INTEGER DEFAULT 0, is_sent INTEGER DEFAULT 0,
            has_dd_results INTEGER DEFAULT 0, is_service_message INTEGER DEFAULT 0, is_forward INTEGER DEFAULT 0, was_downgraded INTEGER DEFAULT 0,
            is_archive INTEGER DEFAULT 0, cache_has_attachments INTEGER DEFAULT 0, cache_roomnames TEXT, was_data_detected INTEGER DEFAULT 0,
            was_deduplicated INTEGER DEFAULT 0, is_audio_message INTEGER DEFAULT 0, is_played INTEGER DEFAULT 0, date_played INTEGER,
            item_type INTEGER DEFAULT 0, other_handle INTEGER DEFAULT 0, group_title TEXT, group_action_type INTEGER DEFAULT 0,
            share_status INTEGER DEFAULT 0, share_direction INTEGER DEFAULT 0, is_expirable INTEGER DEFAULT 0, expire_state INTEGER DEFAULT 0,
            message_action_type INTEGER DEFAULT 0, message_source INTEGER DEFAULT 0, associated_message_guid TEXT,
            associated_message_type INTEGER DEFAULT 0, balloon_bundle_id TEXT, payload_data BLOB, expressive_send_style_id TEXT,
            associated_message_range_location INTEGER DEFAULT 0, associated_message_range_length INTEGER DEFAULT 0,
            time_expressive_send_played INTEGER, message_summary_info BLOB, ck_sync_state INTEGER DEFAULT 0, ck_record_id TEXT,
            ck_record_change_tag TEXT, destination_caller_id TEXT, is_corrupt INTEGER DEFAULT 0, reply_to_guid TEXT, sort_id INTEGER,
            is_spam INTEGER DEFAULT 0, has_unseen_mention INTEGER DEFAULT 0, thread_originator_guid TEXT, thread_originator_part TEXT,
            syndication_ranges TEXT, synced_syndication_ranges TEXT, was_delivered_quietly INTEGER DEFAULT 0,
            did_notify_recipient INTEGER DEFAULT 0, date_retracted INTEGER DEFAULT 0, date_edited INTEGER DEFAULT 0,
            was_detonated INTEGER DEFAULT 0, part_count INTEGER, is_stewie INTEGER DEFAULT 0, is_kt_verified INTEGER DEFAULT 0,
            is_sos INTEGER DEFAULT 0, is_critical INTEGER DEFAULT 0, bia_reference_id TEXT DEFAULT NULL, fallback_hash TEXT DEFAULT NULL);
        CREATE TABLE chat (ROWID INTEGER PRIMARY KEY AUTOINCREMENT, guid TEXT UNIQUE NOT NULL, style INTEGER, state INTEGER, account_id TEXT,
            properties BLOB, chat_identifier TEXT, service_name TEXT, room_name TEXT, account_login TEXT, is_archived INTEGER DEFAULT 0,
            last_addressed_handle TEXT, display_name TEXT, group_id TEXT, is_filtered INTEGER DEFAULT 0, successful_query INTEGER,
            engram_id TEXT, server_change_token TEXT, ck_sync_state INTEGER DEFAULT 0, original_group_id TEXT,
            last_read_message_timestamp INTEGER DEFAULT 0, cloudkit_record_id TEXT, last_addressed_sim_id TEXT, is_blackholed INTEGER DEFAULT 0,
            syndication_date INTEGER DEFAULT 0, syndication_type INTEGER DEFAULT 0, is_recovered INTEGER DEFAULT 0,
            is_deleting_incoming_messages INTEGER DEFAULT 0);
        CREATE TABLE handle (ROWID INTEGER PRIMARY KEY AUTOINCREMENT UNIQUE, id TEXT NOT NULL, country TEXT, service TEXT NOT NULL,
            uncanonicalized_id TEXT, person_centric_id TEXT, UNIQUE (id, service));
        CREATE TABLE chat_message_join (chat_id INTEGER REFERENCES chat (ROWID) ON DELETE CASCADE,
            message_id INTEGER REFERENCES message (ROWID) ON DELETE CASCADE, message_date INTEGER DEFAULT 0, PRIMARY KEY (chat_id, message_id));
        CREATE TABLE chat_handle_join (chat_id INTEGER REFERENCES chat (ROWID) ON DELETE CASCADE,
            handle_id INTEGER REFERENCES handle (ROWID) ON DELETE CASCADE, UNIQUE(chat_id, handle_id));
        CREATE TABLE attachment (ROWID INTEGER PRIMARY KEY AUTOINCREMENT, guid TEXT UNIQUE NOT NULL, created_date INTEGER DEFAULT 0,
            start_date INTEGER DEFAULT 0, filename TEXT, uti TEXT, mime_type TEXT, transfer_state INTEGER DEFAULT 0, is_outgoing INTEGER DEFAULT 0,
            user_info BLOB, transfer_name TEXT, total_bytes INTEGER DEFAULT 0, is_sticker INTEGER DEFAULT 0, sticker_user_info BLOB,
            attribution_info BLOB, hide_attachment INTEGER DEFAULT 0, ck_sync_state INTEGER DEFAULT 0, ck_server_change_token_blob BLOB,
            ck_record_id TEXT, original_guid TEXT UNIQUE NOT NULL, is_commsafety_sensitive INTEGER DEFAULT 0,
            emoji_image_content_identifier TEXT DEFAULT NULL, emoji_image_short_description TEXT DEFAULT NULL,
            preview_generation_state INTEGER DEFAULT 0);
        CREATE TABLE message_attachment_join (message_id INTEGER REFERENCES message (ROWID) ON DELETE CASCADE,
            attachment_id INTEGER REFERENCES attachment (ROWID) ON DELETE CASCADE, UNIQUE(message_id, attachment_id));
        CREATE INDEX chat_message_join_idx_message_date_id_chat_id ON chat_message_join(chat_id, message_date, message_id);
    """

    /**
     * Three conversations, newest first: Sam (iMessage), "Saturday" (a group with Sam and Alex)
     * and a number nobody has a name for (SMS). Among them, what isn't shown: a tapback, a group's
     * rename and a message that was unsent.
     */
    private val ROWS = """
        INSERT INTO handle (ROWID, id, service) VALUES (1, '+15550100001', 'iMessage'), (2, 'alex@example.com', 'iMessage'), (3, '+15550100003', 'SMS');
        INSERT INTO chat (ROWID, guid, style, chat_identifier, service_name, display_name) VALUES
            (1, 'iMessage;-;+15550100001', 45, '+15550100001', 'iMessage', ''),
            (2, 'iMessage;+;chat100', 43, 'chat100', 'iMessage', 'Saturday'),
            (3, 'SMS;-;+15550100003', 45, '+15550100003', 'SMS', NULL);
        INSERT INTO chat_handle_join VALUES (1, 1), (2, 1), (2, 2), (3, 3);
        INSERT INTO message (ROWID, guid, text, attributedBody, handle_id, service, date, date_read, date_delivered, is_delivered, is_from_me, is_read, is_sent, error, item_type, associated_message_type, cache_has_attachments, date_retracted) VALUES
            (1, 'm1', 'Did you get the tickets?', NULL, 1, 'iMessage', ${at(100)}, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0),
            (2, 'm2', NULL, X'$CAFE', 1, 'iMessage', ${at(200)}, ${at(250)}, ${at(210)}, 1, 1, 1, 1, 0, 0, 0, 0, 0),
            (3, 'm3', 'Loved a message', NULL, 1, 'iMessage', ${at(300)}, 0, 0, 1, 0, 0, 0, 0, 0, 2000, 0, 0),
            (4, 'm4', NULL, X'$HALF_SIX', 1, 'iMessage', ${at(400)}, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0),
            (5, 'm5', 'See you there', NULL, 2, 'iMessage', ${at(150)}, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0),
            (6, 'm6', NULL, NULL, 2, 'iMessage', ${at(160)}, 0, 0, 1, 0, 1, 0, 0, 1, 0, 0, 0),
            (7, 'm7', '${'￼'}', NULL, 0, 'iMessage', ${at(300)}, 0, 0, 0, 1, 1, 1, 0, 0, 0, 1, 0),
            (8, 'm8', NULL, X'$LONG', 3, 'SMS', ${at(50)}, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0),
            (9, 'm9', 'This did not go', NULL, 1, 'iMessage', ${at(60)}, 0, 0, 0, 1, 1, 0, 22, 0, 0, 0, 0),
            (10, 'm10', 'Taken back', NULL, 1, 'iMessage', ${at(70)}, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, ${at(80)});
        INSERT INTO chat_message_join VALUES (1, 1, ${at(100)}), (1, 2, ${at(200)}), (1, 3, ${at(300)}), (1, 4, ${at(400)}),
            (2, 5, ${at(150)}), (2, 6, ${at(160)}), (2, 7, ${at(300)}), (3, 8, ${at(50)}), (1, 9, ${at(60)}), (1, 10, ${at(70)});
        INSERT INTO attachment (ROWID, guid, original_guid, filename, uti, mime_type, transfer_name, total_bytes, hide_attachment) VALUES
            (1, 'a1', 'a1', '~/Library/Messages/Attachments/ab/01/a1/photo.jpg', 'public.jpeg', 'image/jpeg', 'photo.jpg', 100, 0),
            (2, 'a2', 'a2', '~/Library/Messages/Attachments/ab/02/a2/preview.png', 'public.png', 'image/png', 'preview.png', 10, 1),
            (3, 'a3', 'a3', '/etc/hosts', 'public.text', 'text/plain', 'hosts', 10, 0);
        INSERT INTO message_attachment_join VALUES (7, 1), (7, 2);
    """

    /** Makes the database at [db], and the attachment Messages would have kept in [home]. */
    fun make(db: File, home: File) {
        db.parentFile.mkdirs()
        sqlite(db, SCHEMA + ROWS)
        File(home, "Library/Messages/Attachments/ab/01/a1/photo.jpg").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(100) { it.toByte() })
        }
    }

    /** Runs [sql] on [db] with macOS's sqlite3 tool, as Messages would write to it. */
    fun sqlite(db: File, sql: String) {
        val process = ProcessBuilder("/usr/bin/sqlite3", db.absolutePath).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(sql) }
        val said = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0 && said.isBlank()) { "sqlite3 said: $said" }
    }
}
