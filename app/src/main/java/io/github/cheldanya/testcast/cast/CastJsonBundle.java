package io.github.cheldanya.testcast.cast;

import android.content.Context;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.util.AtomicFile;
import android.security.keystore.KeyProperties;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Imports the public Cast Audio Receiver Lab JSON manifest format.
 *
 * The source JSON is never copied into the APK or repository. It is validated
 * and stored encrypted with an Android Keystore AES-GCM key in app-private storage.
 */
public final class CastJsonBundle {
    private static final String TAG = "TestCast/CastJson";
    private static final String FILE_NAME = "cast-json-credentials.bin";
    private static final String KEY_ALIAS = "testcast-cast-json-import-v1";
    private static final int MAX_JSON_BYTES = 8 * 1024 * 1024;
    private static final int MAX_WINDOWS = 1200;
    private static final int MAX_CERT_BYTES = 16 * 1024;
    private static final int MAX_KEY_BYTES = 16 * 1024;
    private static final int MAX_SIGNATURE_BYTES = 2048;
    private static final String RELEASE_SHA256 = "97ac49c254dfdd9ef4a140481ffbff9d62d1bad9aa3909f5e06ea211691af7ef";

    public static final class Credentials {
        public final PrivateKey tlsPrivateKey;
        public final X509Certificate tlsCertificate;
        public final X509Certificate deviceAuthCertificate;
        public final List<X509Certificate> deviceAuthChain;
        public final byte[] signatureSha1;
        public final byte[] signatureSha256;
        public final int windowCount;
        public final int windowIndex;

        Credentials(PrivateKey key, X509Certificate tls, X509Certificate auth,
                    List<X509Certificate> chain, byte[] sha1, byte[] sha256, int count, int index) {
            tlsPrivateKey = key;
            tlsCertificate = tls;
            deviceAuthCertificate = auth;
            deviceAuthChain = Collections.unmodifiableList(new ArrayList<>(chain));
            signatureSha1 = sha1;
            signatureSha256 = sha256;
            windowCount = count;
            windowIndex = index;
        }

        public byte[] signatureForHash(int hashAlgorithm) {
            if (hashAlgorithm == 0) return signatureSha1.clone();
            if (hashAlgorithm == 1) return signatureSha256.clone();
            throw new IllegalArgumentException("Unsupported Cast hash algorithm: " + hashAlgorithm);
        }

        public String summary() {
            return "Cast JSON проверен · окно " + (windowIndex + 1) + "/" + windowCount
                    + " · текущий TLS-сертификат до " + tlsCertificate.getNotAfter();
        }
    }

    public static final class ImportResult {
        public final Credentials credentials;
        ImportResult(Credentials value) { credentials = value; }
        public String summary() { return credentials.summary(); }
    }

    public static ImportResult importFromUri(Context context, Uri uri) throws Exception {
        if (uri == null) throw new IllegalArgumentException("JSON-файл не выбран");
        byte[] source;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IllegalArgumentException("Не удалось открыть JSON-файл");
            source = readBounded(input, MAX_JSON_BYTES);
        }
        String digest = hex(MessageDigest.getInstance("SHA-256").digest(source));
        if (source.length != 2742207 || !RELEASE_SHA256.equals(digest)) {
            java.util.Arrays.fill(source, (byte) 0);
            throw new IllegalArgumentException("SHA-256 не совпадает с опубликованным bundle 2026.09.20");
        }
        String json = new String(source, StandardCharsets.UTF_8);
        Credentials current = parseAndValidate(json, true);
        store(context, source);
        java.util.Arrays.fill(source, (byte) 0);
        return new ImportResult(current);
    }

    public static Credentials load(Context context) throws Exception {
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.isFile()) return null;
        byte[] encrypted;
        try (FileInputStream input = new FileInputStream(file)) {
            encrypted = readBounded(input, MAX_JSON_BYTES + 64);
        }
        if (encrypted.length < 13) throw new IllegalStateException("Сохранённый Cast JSON повреждён");
        byte[] iv = java.util.Arrays.copyOfRange(encrypted, 0, 12);
        byte[] cipherText = java.util.Arrays.copyOfRange(encrypted, 12, encrypted.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateStorageKey(), new GCMParameterSpec(128, iv));
        byte[] plain = cipher.doFinal(cipherText);
        try {
            return parseAndValidate(new String(plain, StandardCharsets.UTF_8), false);
        } finally {
            java.util.Arrays.fill(plain, (byte) 0);
        }
    }

    public static String status(Context context) {
        try {
            Credentials credentials = load(context);
            return credentials == null ? "DeviceAuth: Cast JSON не импортирован"
                    : "DeviceAuth: " + credentials.summary();
        } catch (Exception error) {
            return "DeviceAuth: сохранённый Cast JSON не прошёл проверку";
        }
    }

    private static Credentials parseAndValidate(String json, boolean verifyAll) throws Exception {
        JSONObject root = new JSONObject(json);
        X509Certificate auth = parseCertificate(root.getString("cpu"));
        List<X509Certificate> chain = parseCertificates(root.getString("ica"));
        if (chain.isEmpty()) throw new IllegalArgumentException("В JSON отсутствует intermediate certificate");
        X509Certificate issuer = chain.get(0);
        if (!auth.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())) {
            throw new IllegalArgumentException("DeviceAuth и intermediate сертификаты не образуют цепочку");
        }
        auth.verify(issuer.getPublicKey());
        auth.checkValidity();
        for (int i = 0; i < chain.size(); i++) {
            X509Certificate cert = chain.get(i);
            cert.checkValidity();
            if (i + 1 < chain.size()) {
                if (!cert.getIssuerX500Principal().equals(chain.get(i + 1).getSubjectX500Principal())) {
                    throw new IllegalArgumentException("Разрыв в цепочке intermediate сертификатов");
                }
                cert.verify(chain.get(i + 1).getPublicKey());
            }
        }

        JSONArray windows = root.getJSONArray("certs");
        if (windows.length() < 1 || windows.length() > MAX_WINDOWS) {
            throw new IllegalArgumentException("Недопустимое количество сертификатных окон");
        }
        long now = System.currentTimeMillis();
        Credentials selected = null;
        long previousStart = Long.MIN_VALUE;
        long previousEnd = Long.MIN_VALUE;

        for (int i = 0; i < windows.length(); i++) {
            JSONObject item = windows.getJSONObject(i);
            X509Certificate tls = parseCertificate(item.getString("pu"));
            long start = tls.getNotBefore().getTime();
            long end = tls.getNotAfter().getTime();
            if (end <= start || end - start > 72L * 60L * 60L * 1000L
                    || (previousStart != Long.MIN_VALUE && start <= previousStart)) {
                throw new IllegalArgumentException("Сертификатные окна не упорядочены или имеют неверный срок");
            }
            if (previousEnd != Long.MIN_VALUE && start < previousEnd) {
                throw new IllegalArgumentException("Сертификатные окна перекрываются");
            }
            previousStart = start;
            previousEnd = end;

            if (!verifyAll && !(start <= now && now < end)) continue;

            PrivateKey key = parsePrivateKey(item.getString("pr"));
            if (!(key instanceof RSAPrivateCrtKey)
                    || ((RSAPrivateCrtKey) key).getModulus().bitLength() != 2048
                    || !(tls.getPublicKey() instanceof java.security.interfaces.RSAPublicKey)
                    || ((java.security.interfaces.RSAPublicKey) tls.getPublicKey()).getModulus().bitLength() != 2048) {
                throw new IllegalArgumentException("TLS-ключ и сертификат должны использовать RSA-2048");
            }
            RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) key;
            java.security.interfaces.RSAPublicKey publicKey =
                    (java.security.interfaces.RSAPublicKey) tls.getPublicKey();
            if (!rsa.getModulus().equals(publicKey.getModulus())
                    || !rsa.getPublicExponent().equals(publicKey.getPublicExponent())) {
                throw new IllegalArgumentException("TLS private key не соответствует сертификату окна " + (i + 1));
            }
            tls.verify(tls.getPublicKey());

            byte[] sha1 = decodeSignature(item.getString("sig_sha1"));
            byte[] sha256 = decodeSignature(item.getString("sig_sha256"));
            verifySignature(auth, tls, sha1, "SHA1withRSA", i);
            verifySignature(auth, tls, sha256, "SHA256withRSA", i);

            if (start <= now && now < end) {
                List<X509Certificate> authChain = new ArrayList<>();
                authChain.add(auth);
                authChain.addAll(chain);
                selected = new Credentials(key, tls, auth, authChain, sha1, sha256, windows.length(), i);
            }
            if (!verifyAll && selected != null) break;
        }

        if (selected == null) {
            throw new IllegalArgumentException("JSON не содержит сертификата, действующего сейчас");
        }
        return selected;
    }

    private static void verifySignature(X509Certificate auth, X509Certificate tls,
                                        byte[] signatureBytes, String algorithm, int index)
            throws Exception {
        if (!(auth.getPublicKey() instanceof java.security.interfaces.RSAPublicKey)
                || ((java.security.interfaces.RSAPublicKey) auth.getPublicKey()).getModulus().bitLength() != 2048
                || signatureBytes.length != 256) {
            throw new IllegalArgumentException("DeviceAuth требует RSA-2048 и 256-байтную подпись");
        }
        Signature verifier = Signature.getInstance(algorithm);
        verifier.initVerify(auth.getPublicKey());
        verifier.update(tls.getEncoded());
        if (!verifier.verify(signatureBytes)) {
            throw new IllegalArgumentException("DeviceAuth подпись " + algorithm
                    + " не прошла проверку в окне " + (index + 1));
        }
    }

    private static X509Certificate parseCertificate(String pem) throws Exception {
        byte[] der = decodePem(pem, "CERTIFICATE", MAX_CERT_BYTES);
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(der));
    }

    private static List<X509Certificate> parseCertificates(String pem) throws Exception {
        List<X509Certificate> result = new ArrayList<>();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----",
                java.util.regex.Pattern.DOTALL).matcher(pem);
        while (matcher.find()) {
            String block = "-----BEGIN CERTIFICATE-----" + matcher.group(1)
                    + "-----END CERTIFICATE-----";
            result.add(parseCertificate(block));
            if (result.size() > 8) throw new IllegalArgumentException("Слишком длинная цепочка сертификатов");
        }
        return result;
    }

    private static PrivateKey parsePrivateKey(String pem) throws Exception {
        byte[] der = decodePem(pem, "PRIVATE KEY", MAX_KEY_BYTES);
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static byte[] decodePem(String pem, String label, int maxBytes) {
        String begin = "-----BEGIN " + label + "-----";
        String end = "-----END " + label + "-----";
        int start = pem.indexOf(begin);
        int finish = pem.indexOf(end);
        if (start < 0 || finish <= start) throw new IllegalArgumentException("Некорректный PEM: " + label);
        String body = pem.substring(start + begin.length(), finish).replaceAll("\\s", "");
        byte[] decoded = android.util.Base64.decode(body, android.util.Base64.DEFAULT);
        if (decoded.length == 0 || decoded.length > maxBytes) {
            throw new IllegalArgumentException("Недопустимый размер PEM: " + label);
        }
        return decoded;
    }

    private static byte[] decodeSignature(String encoded) {
        byte[] result = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
        if (result.length < 128 || result.length > MAX_SIGNATURE_BYTES) {
            throw new IllegalArgumentException("Недопустимый размер DeviceAuth-подписи");
        }
        return result;
    }

    private static byte[] readBounded(InputStream input, int maxBytes) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) throw new IllegalArgumentException("JSON больше допустимых 8 МБ");
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static void store(Context context, byte[] plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateStorageKey());
        byte[] encrypted = cipher.doFinal(plain);
        byte[] iv = cipher.getIV();
        AtomicFile atomic = new AtomicFile(new File(context.getFilesDir(), FILE_NAME));
        FileOutputStream output = null;
        try {
            output = atomic.startWrite();
            output.write(iv);
            output.write(encrypted);
            atomic.finishWrite(output);
        } catch (Exception error) {
            if (output != null) atomic.failWrite(output);
            throw error;
        } finally {
            java.util.Arrays.fill(encrypted, (byte) 0);
        }
    }

    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) result.append(String.format(Locale.US, "%02x", item & 0xff));
        return result.toString();
    }

    private static SecretKey getOrCreateStorageKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        java.security.Key existing = store.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    private CastJsonBundle() { }
}
