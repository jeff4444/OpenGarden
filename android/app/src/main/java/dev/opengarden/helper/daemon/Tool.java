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

package dev.opengarden.helper.daemon;

import android.content.ClipData;
import android.content.ClipDescription;

import java.nio.charset.StandardCharsets;

/**
 * Diagnostics, run as shell:
 *   CLASSPATH=$(pm path dev.opengarden.dev | head -1 | cut -d: -f2) app_process / dev.opengarden.helper.daemon.Tool get
 * Prints what is on the clipboard (types, sizes and hashes; never the contents).
 *   ... Tool set "some text"   puts plain text on the clipboard, as the shell.
 *   ... Tool live SECONDS START_JSON [ACTION@SECONDS ...]   debug builds only: stands in for the
 *       app and runs one live session through the running helper (see LiveTest).
 */
public final class Tool {
    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "get";
        if (cmd.equals("live") || cmd.equals("live-daemon")) {
            LiveTest.run(args);
            System.exit(0);
            return;
        }
        if (cmd.equals("encode")) {
            LiveTest.encode(args);
            System.exit(0);
            return;
        }
        ShellClipboard cb = new ShellClipboard();
        if (cmd.equals("set") && args.length > 1) {
            System.out.println(cb.set(ClipData.newPlainText("tool", args[1])) ? "ok" : "failed");
            return;
        }
        ClipData cd = cb.get();
        if (cd == null) {
            System.out.println("clipboard: empty, or phone locked");
            return;
        }
        ClipDescription d = cd.getDescription();
        StringBuilder sb = new StringBuilder("mimes=");
        for (int i = 0; i < d.getMimeTypeCount(); i++) sb.append(i > 0 ? "," : "").append(d.getMimeType(i));
        if (d.getExtras() != null) sb.append(" extras=").append(d.getExtras().keySet());
        for (int i = 0; i < cd.getItemCount(); i++) {
            ClipData.Item it = cd.getItemAt(i);
            sb.append("\nitem ").append(i).append(':');
            if (it.getText() != null) {
                byte[] b = it.getText().toString().getBytes(StandardCharsets.UTF_8);
                sb.append(" text len=").append(b.length).append(" sha256=").append(Io.sha256(b), 0, 16);
            }
            if (it.getHtmlText() != null) sb.append(" html len=").append(it.getHtmlText().length());
            if (it.getUri() != null) sb.append(" uri=").append(it.getUri());
        }
        System.out.println(sb);
    }
}
