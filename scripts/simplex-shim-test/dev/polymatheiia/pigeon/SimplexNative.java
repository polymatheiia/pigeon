package dev.polymatheiia.pigeon;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Stands in for SimplexNative.kt on a computer: the same class and method names, so the same C symbols bind. */
public class SimplexNative {
    native void initHS();
    native byte[] chatMigrateInit(byte[] path, byte[] key, byte[] confirm, long[] ctrl);
    native byte[] chatCloseStore(long ctrl);
    native byte[] chatSendCmd(long ctrl, byte[] cmd);
    native byte[] chatRecvMsgWait(long ctrl, int waitUS);
    native byte[] chatEncryptFile(long ctrl, byte[] from, byte[] to);
    native byte[] chatDecryptFile(byte[] from, byte[] key, byte[] nonce, byte[] to);

    static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static String s(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   - " : "FAIL - ") + what);
        if (!ok) System.exit(1);
    }
    static String field(String json, String name) {
        int i = json.indexOf("\"" + name + "\":\"") + name.length() + 4;
        return json.substring(i, json.indexOf('"', i));
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        File dir = new File(args[1]);
        SimplexNative core = new SimplexNative();
        core.initHS();
        String[] names = {"one", "two"};
        long[] open = new long[2];
        for (int i = 0; i < 2; i++) {
            long[] ctrl = new long[1];
            String said = s(core.chatMigrateInit(b(dir + "/" + names[i]), b("test-key-" + names[i]), b("yesUp"), ctrl));
            check(said.contains("\"ok\"") && ctrl[0] != 0, "database " + names[i] + " opens");
            open[i] = ctrl[0];
        }
        // Emoji are where JNI's own strings would break.
        String name = "test \uD83D\uDC26 \u017C";
        String made = s(core.chatSendCmd(open[0], b("/_create user {\"profile\":{\"displayName\":\"" + name + "\",\"fullName\":\"\"},\"pastTimestamp\":false}")));
        check(made.contains("\"activeUser\"") && made.contains(name), "a profile with an emoji comes back unchanged");
        check(!s(core.chatSendCmd(open[1], b("/users"))).contains(name), "the other database does not know it");
        core.chatRecvMsgWait(open[0], 1000);
        check(true, "waiting for an event returns");

        File plain = new File(dir, "plain"), sealed = new File(dir, "sealed"), back = new File(dir, "back");
        byte[] content = b("pigeon".repeat(20000));
        Files.write(plain.toPath(), content);
        String enc = s(core.chatEncryptFile(open[0], b(plain.getPath()), b(sealed.getPath())));
        String key = field(enc, "fileKey"), nonce = field(enc, "fileNonce");
        check(sealed.length() > 0 && !Arrays.equals(content, Files.readAllBytes(sealed.toPath())), "a file is encrypted");
        String err = s(core.chatDecryptFile(b(sealed.getPath()), b(key), b(nonce), b(back.getPath())));
        check(err.isEmpty() && Arrays.equals(content, Files.readAllBytes(back.toPath())), "and comes back the same");

        for (long c : open) check(s(core.chatCloseStore(c)).isEmpty(), "closes");
        String wrong = s(core.chatMigrateInit(b(dir + "/one"), b("another-key"), b("yesUp"), new long[1]));
        check(wrong.contains("errorNotADatabase"), "a wrong key is refused");
        System.out.println("PASS");
    }
}
