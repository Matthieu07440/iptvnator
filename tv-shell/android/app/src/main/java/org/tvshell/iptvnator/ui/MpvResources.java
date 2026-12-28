package org.tvshell.iptvnator.ui;

import android.content.Context;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Enumeration;

/** What libmpv reads from files on Android: a subtitle font and the certificate authorities. */
final class MpvResources {
    static final String AUTHORITIES = "authorities.pem";
    private static final String FONT = "subfont.ttf";
    private static final String[] SYSTEM_FONTS = {
        "Roboto-Regular.ttf", "NotoSans-Regular.ttf", "DroidSans.ttf",
    };
    private static final long MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000;

    private MpvResources() {
    }

    /** The configuration directory. A missing file costs subtitles or https there, never playback. */
    static File prepare(Context context) {
        File directory = new File(context.getFilesDir(), "mpv");
        if (!directory.isDirectory() && !directory.mkdirs()) return directory;
        File font = new File(directory, FONT);
        if (!font.exists()) {
            for (String name : SYSTEM_FONTS) {
                File source = new File("/system/fonts", name);
                if (source.canRead() && write(font, out -> copy(source, out))) break;
            }
        }
        File authorities = new File(directory, AUTHORITIES);
        // Android updates its authorities with the system.
        if (System.currentTimeMillis() - authorities.lastModified() > MAX_AGE_MS)
            write(authorities, MpvResources::exportAuthorities);
        return directory;
    }

    private interface Content {
        void writeTo(OutputStream out) throws IOException, GeneralSecurityException;
    }

    private static boolean write(File target, Content content) {
        File partial = new File(target.getPath() + ".part");
        try {
            try (OutputStream out = new FileOutputStream(partial)) {
                content.writeTo(out);
            }
            return partial.renameTo(target);
        } catch (IOException | GeneralSecurityException failure) {
            return false;
        } finally {
            partial.delete();
        }
    }

    private static void copy(File source, OutputStream out) throws IOException {
        try (InputStream in = new FileInputStream(source)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
    }

    private static void exportAuthorities(OutputStream out) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("AndroidCAStore");
        store.load(null);
        int count = 0;
        for (Enumeration<String> names = store.aliases(); names.hasMoreElements();) {
            String name = names.nextElement();
            // The apps' default: authorities the user added are not trusted.
            if (!name.startsWith("system:")) continue;
            Certificate authority = store.getCertificate(name);
            if (authority == null) continue;
            out.write(("-----BEGIN CERTIFICATE-----\n" + Base64.encodeToString(authority.getEncoded(), Base64.DEFAULT)
                + "-----END CERTIFICATE-----\n").getBytes(StandardCharsets.US_ASCII));
            count++;
        }
        if (count == 0) throw new IOException("No certificate authority");
    }
}
