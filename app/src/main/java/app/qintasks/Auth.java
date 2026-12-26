package app.qintasks;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * Google sign-in without Play Services: OAuth in the phone's browser with PKCE, using an
 * "Android" client with its custom URI scheme enabled. Network calls block.
 */
final class Auth {
    private static final String REDIRECT = "app.qintasks:/oauth2redirect";
    private static final String SCOPE = "https://www.googleapis.com/auth/tasks";
    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";

    /** There is no usable sign-in; the person has to sign in (again). */
    static final class SignedOut extends IOException {
        SignedOut() {
            super("Signed out");
        }
    }

    private final Context context;
    private final SharedPreferences sp;

    Auth(Context c) {
        context = c.getApplicationContext();
        sp = context.getSharedPreferences("auth", Context.MODE_PRIVATE);
    }

    boolean signedIn() {
        return !sp.getString("refresh", "").isEmpty();
    }

    String clientId() {
        String typed = sp.getString("client_id", "");
        return typed.isEmpty() ? context.getString(R.string.google_client_id) : typed;
    }

    void setClientId(String id) {
        sp.edit().putString("client_id", id.trim()).apply();
    }

    /** SHA-1 of this build's signing certificate, which the Google Cloud client needs. */
    String certificate() {
        try {
            PackageInfo p = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            byte[] cert = p.signingInfo.getApkContentsSigners()[0].toByteArray();
            StringBuilder out = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-1").digest(cert)) {
                if (out.length() > 0) out.append(':');
                out.append(String.format("%02X", b));
            }
            return out.toString();
        } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException e) {
            return "unknown";
        }
    }

    private static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static String random() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return b64(b);
    }

    /** The browser page to open. Remembers the verifier in case the app is killed meanwhile. */
    Intent signInIntent() {
        String verifier = random(), state = random();
        sp.edit().putString("verifier", verifier).putString("state", state).apply();
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        Uri url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
                .appendQueryParameter("client_id", clientId())
                .appendQueryParameter("redirect_uri", REDIRECT)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("scope", SCOPE)
                .appendQueryParameter("state", state)
                .appendQueryParameter("code_challenge", b64(hash))
                .appendQueryParameter("code_challenge_method", "S256")
                .build();
        return new Intent(Intent.ACTION_VIEW, url);
    }

    /** Exchanges the code from the redirect for tokens. */
    void finish(Uri redirect) throws IOException, JSONException {
        String state = sp.getString("state", "");
        if (state.isEmpty() || !state.equals(redirect.getQueryParameter("state"))) {
            throw new IOException("Sign-in expired, try again");
        }
        String code = redirect.getQueryParameter("code");
        if (code == null) throw new IOException("Sign-in cancelled");
        JSONObject r = Net.form(TOKEN_URL, "grant_type=authorization_code"
                + "&code=" + Api.enc(code)
                + "&client_id=" + Api.enc(clientId())
                + "&redirect_uri=" + Api.enc(REDIRECT)
                + "&code_verifier=" + Api.enc(sp.getString("verifier", "")));
        // Google lets people untick individual permissions.
        if (!r.optString("scope").contains(SCOPE)) throw new IOException("Tasks access was not allowed");
        store(r);
        sp.edit().remove("state").remove("verifier").apply();
    }

    private void store(JSONObject r) throws JSONException {
        SharedPreferences.Editor e = sp.edit()
                .putString("access", r.getString("access_token"))
                .putLong("expires", System.currentTimeMillis() + (r.optLong("expires_in", 3600) - 60) * 1000);
        if (r.has("refresh_token")) e.putString("refresh", r.getString("refresh_token"));
        e.apply();
    }

    /** A valid access token, refreshed if needed. */
    String token(boolean forceRefresh) throws IOException, JSONException {
        if (!signedIn()) throw new SignedOut();
        if (!forceRefresh && System.currentTimeMillis() < sp.getLong("expires", 0)) {
            return sp.getString("access", "");
        }
        try {
            store(Net.form(TOKEN_URL, "grant_type=refresh_token"
                    + "&refresh_token=" + Api.enc(sp.getString("refresh", ""))
                    + "&client_id=" + Api.enc(clientId())));
        } catch (Api.HttpError e) {
            if (e.code == 400 && e.getMessage().contains("invalid_grant")) {
                forget();
                throw new SignedOut();
            }
            throw e;
        }
        return sp.getString("access", "");
    }

    private void forget() {
        sp.edit().remove("refresh").remove("access").remove("expires").apply();
    }

    /** Signs out here and asks Google to revoke the grant. */
    String signOut() {
        String refresh = sp.getString("refresh", "");
        forget();
        return refresh;
    }

    static void revoke(String refresh) {
        try {
            Net.form("https://oauth2.googleapis.com/revoke", "token=" + Api.enc(refresh));
        } catch (IOException | JSONException ignored) {
            // Offline: the grant can still be removed at myaccount.google.com.
        }
    }
}
