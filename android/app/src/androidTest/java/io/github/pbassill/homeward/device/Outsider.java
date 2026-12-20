package io.github.pbassill.homeward.device;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Another app, as far as Android can tell. emulator/run.py asks it, with "adb shell content call", to do what any app
 * on a child's phone might try.
 *
 * This is Java on purpose. The build leaves libraries that Homeward has, Kotlin's among them, out of the test app, and
 * in this process Homeward is not there to lend them.
 */
public final class Outsider extends ContentProvider {
    private static final String HOMEWARD = "io.github.pbassill.homeward";
    private static final int PATIENCE_MILLIS = 4_000;

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        result.putString("outcome", outcomeOf(method, arg));
        return result;
    }

    private String outcomeOf(String method, String arg) {
        try {
            switch (method) {
                case "connect":
                    return "reached:" + greetingFrom(arg);
                case "lookup":
                    InetAddress[] found = InetAddress.getAllByName(arg);
                    return "found:" + found.length;
                case "startSosService":
                    getContext().startForegroundService(new Intent().setClassName(HOMEWARD, HOMEWARD + ".sos.SosService"));
                    return "started";
                default:
                    return "unknown";
            }
        } catch (Exception e) {
            return "refused:" + e.getClass().getSimpleName();
        }
    }

    /** The computer's probe says a word to whoever connects, so a connection that leads nowhere does not count. */
    private static String greetingFrom(String address) throws Exception {
        int colon = address.lastIndexOf(':');
        InetSocketAddress target =
                new InetSocketAddress(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1)));
        try (Socket socket = new Socket()) {
            socket.connect(target, PATIENCE_MILLIS);
            socket.setSoTimeout(PATIENCE_MILLIS);
            InputStreamReader in = new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII);
            return new BufferedReader(in).readLine();
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
