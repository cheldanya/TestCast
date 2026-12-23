package io.github.cheldanya.testcast.cast;

import android.content.Context;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.DERPrintableString;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPrivateCrtKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Imports the credential material from an unmodified Shanocast patch into
 * encrypted app-private storage. No patch data is compiled into the APK.
 */
public final class ShanocastPatchBundle {
    private static final String TAG = "TestCast/Shanocast";
    private static final String FILE_NAME = "shanocast-credentials.bin";
    private static final String KEY_ALIAS = "testcast-shanocast-import-v1";
    private static final int MAGIC = 0x53484331; // SHC1
    private static final int VERSION = 1;
    private static final int MAX_PATCH_BYTES = 2 * 1024 * 1024;
    private static final int SIGNATURE_BYTES = 256;
    private static final long START_EPOCH_SECONDS = 1692057600L;
    private static final int WINDOW_SECONDS = 2 * 24 * 60 * 60;
    private static final int TLS_CERTIFICATE_DURATION_SECONDS = WINDOW_SECONDS;
    private static final String TLS_COMMON_NAME = "4aa9ca2e-c340-11ea-8000-18ba395587df";
    // Shanocast seeds Open Screen's static certificate serial counter at 0x51c9ac6.
    // The root, intermediate and DeviceAuth leaf are created before the TLS peer.
    private static final int TLS_CERTIFICATE_SERIAL = 0x51c9ac9;
    private static final BouncyCastleProvider BC = new BouncyCastleProvider();

    public static final class Credentials {
        public final PrivateKey tlsPrivateKey;
        public final X509Certificate authCertificate;
        public final X509Certificate intermediateCertificate;
        public final byte[] signatures;
        public final long startEpochSeconds;
        public final int windowSeconds;
        public final int hashAlgorithm; // Cast enum: 0 = SHA-1, 1 = SHA-256.
        public final int tlsCertificateSerial;
        public final boolean printableCommonName;

        Credentials(PrivateKey key, X509Certificate auth, X509Certificate intermediate,
                    byte[] signatures, long start, int window, int hash,
                    int serial, boolean printable) {
            this.tlsPrivateKey = key;
            this.authCertificate = auth;
            this.intermediateCertificate = intermediate;
            this.signatures = signatures;
            this.startEpochSeconds = start;
            this.windowSeconds = window;
            this.hashAlgorithm = hash;
            this.tlsCertificateSerial = serial;
            this.printableCommonName = printable;
        }

        public int signatureCount() { return signatures.length / SIGNATURE_BYTES; }

        public int currentIndex() {
            long now = System.currentTimeMillis() / 1000L;
            long delta = now - startEpochSeconds;
            if (delta < 0) return -1;
            long index = delta / windowSeconds;
            return index >= signatureCount() ? -1 : (int) index;
        }

        public boolean isCurrentWindowAvailable() { return currentIndex() >= 0; }

        public X509Certificate createCurrentTlsCertificate() throws Exception {
            int index = currentIndex();
            if (index < 0) throw new IllegalStateException("Shanocast signature date window is unavailable");
            long epoch = startEpochSeconds + (long) index * windowSeconds;
            return createTlsCertificate(tlsPrivateKey, epoch, TLS_CERTIFICATE_DURATION_SECONDS,
                    tlsCertificateSerial, printableCommonName);
        }

        public byte[] signatureForCurrentWindow() {
            return signatureForWindow(currentIndex());
        }

        public byte[] signatureForWindow(int index) {
            if (index < 0 || index >= signatureCount()) {
                throw new IllegalStateException("Shanocast signature date window is unavailable");
            }
            int offset = index * SIGNATURE_BYTES;
            return java.util.Arrays.copyOfRange(signatures, offset, offset + SIGNATURE_BYTES);
        }

        public String summary() {
            int index = currentIndex();
            String hash = hashAlgorithm == 0 ? "SHA-1" : "SHA-256";
            return "Shanocast patch проверен · " + signatureCount()
                    + " временных подписей · " + hash
                    + (index >= 0 ? " · текущее окно №" + (index + 1) : " · срок таблицы не включает текущую дату");
        }
    }

    public static final class ImportResult {
        public final Credentials credentials;
        ImportResult(Credentials value) { credentials = value; }
        public String summary() { return credentials.summary(); }
    }

    public static ImportResult importFromUri(Context context, Uri uri) throws Exception {
        if (uri == null) throw new IllegalArgumentException("Patch не выбран");
        byte[] source;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IllegalArgumentException("Не удалось открыть patch");
            source = readBounded(input, MAX_PATCH_BYTES);
        }
        String patch = new String(source, StandardCharsets.UTF_8);
        if (!patch.startsWith("diff --git ") || !patch.contains("device_auth_namespace_handler.cc")) {
            throw new IllegalArgumentException("Это не Shanocast patch: не найден ожидаемый diff");
        }

        byte[] authDer = parseArray(patch, "auth_crt");
        byte[] intermediateDer = parseArray(patch, "intermediate_crt");
        byte[] signatures = parseArray(patch, "signatures");
        byte[] tlsKeyDer = parseArray(patch, "peer_key_der");

        requireDeclaredLength(patch, "auth_crt", authDer.length);
        requireDeclaredLength(patch, "intermediate_crt", intermediateDer.length);
        requireDeclaredLength(patch, "signatures", signatures.length);
        requireDeclaredLength(patch, "peer_key_der", tlsKeyDer.length);

        if (authDer.length != 943 || intermediateDer.length != 907
                || signatures.length != 203520
                || signatures.length % SIGNATURE_BYTES != 0
                || tlsKeyDer.length != 1190) {
            throw new IllegalArgumentException("Размеры массивов не соответствуют известному формату Shanocast");
        }
        if (!patch.contains("1692057600") || !patch.contains("kTwoDaysInSeconds")
                || !patch.contains(TLS_COMMON_NAME)) {
            throw new IllegalArgumentException("В patch отсутствуют ожидаемые параметры временных окон/TLS-сертификата");
        }

        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        X509Certificate auth = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(authDer));
        X509Certificate intermediate = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(intermediateDer));
        auth.checkValidity();
        intermediate.checkValidity();
        if (!auth.getIssuerX500Principal().equals(intermediate.getSubjectX500Principal())) {
            throw new IllegalArgumentException("Leaf и intermediate сертификаты не образуют цепочку");
        }
        auth.verify(intermediate.getPublicKey());

        PrivateKey tlsKey = parseRsaPrivateKey(tlsKeyDer);
        if (!(tlsKey instanceof RSAPrivateCrtKey)
                || ((RSAPrivateCrtKey) tlsKey).getModulus().bitLength() != 2048) {
            throw new IllegalArgumentException("peer_key_der не содержит ожидаемый RSA-2048 TLS ключ");
        }

        int currentIndex = (int) ((System.currentTimeMillis() / 1000L - START_EPOCH_SECONDS)
                / WINDOW_SECONDS);
        int count = signatures.length / SIGNATURE_BYTES;
        if (currentIndex < 0 || currentIndex >= count) {
            throw new IllegalArgumentException("Текущая дата вне диапазона импортируемых precomputed signatures");
        }

        // Recreate the exact Open Screen TLS certificate and identify its serial,
        // CN ASN.1 string encoding and digest by verifying the current table entry.
        int foundSerial = TLS_CERTIFICATE_SERIAL;
        boolean printable = true;
        int foundHash = -1;
        // Exact Shanocast certificate profile: fixed serial, 48-hour validity,
        // CN string, no keyUsage extension and SHA1withRSA certificate signature.
        for (int encoding = 0; encoding < 2 && foundHash < 0; encoding++) {
            X509Certificate tlsCert = createTlsCertificate(tlsKey, START_EPOCH_SECONDS
                    + (long) currentIndex * WINDOW_SECONDS,
                    TLS_CERTIFICATE_DURATION_SECONDS, foundSerial, encoding == 0);
            byte[] candidate = signaturesAt(signatures, currentIndex);
            if (verify(candidate, tlsCert.getEncoded(), auth.getPublicKey(), 0)) {
                printable = encoding == 0;
                foundHash = 0;
            } else if (verify(candidate, tlsCert.getEncoded(), auth.getPublicKey(), 1)) {
                printable = encoding == 0;
                foundHash = 1;
            }
        }
        if (foundSerial < 0) {
            throw new IllegalArgumentException("Подпись Shanocast не совпала с TLS-сертификатом Shanocast (serial=0x"
                    + Integer.toHexString(TLS_CERTIFICATE_SERIAL)
                    + ", SHA1withRSA, без keyUsage). Проверь формат patch и дату устройства.");
        }

        int[] checks = new int[]{0, currentIndex, count - 1};
        for (int index : checks) {
            long epoch = START_EPOCH_SECONDS + (long) index * WINDOW_SECONDS;
            X509Certificate tlsCert = createTlsCertificate(tlsKey, epoch, TLS_CERTIFICATE_DURATION_SECONDS,
                    foundSerial, printable);
            if (!verify(signaturesAt(signatures, index), tlsCert.getEncoded(),
                    auth.getPublicKey(), foundHash)) {
                throw new IllegalArgumentException("Контрольная подпись временного окна " + (index + 1) + " не прошла проверку");
            }
        }

        Credentials credentials = new Credentials(tlsKey, auth, intermediate, signatures,
                START_EPOCH_SECONDS, WINDOW_SECONDS, foundHash, foundSerial, printable);
        store(context, credentials);
        deleteLegacyPkcs12(context);
        return new ImportResult(credentials);
    }

    public static Credentials load(Context context) throws Exception {
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.isFile()) return null;
        byte[] encrypted;
        try (FileInputStream input = new FileInputStream(file)) {
            encrypted = readBounded(input, MAX_PATCH_BYTES);
        }
        if (encrypted.length < 13) throw new IllegalStateException("Stored Shanocast bundle is truncated");
        byte[] iv = java.util.Arrays.copyOfRange(encrypted, 0, 12);
        byte[] cipherText = java.util.Arrays.copyOfRange(encrypted, 12, encrypted.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateStorageKey(context), new GCMParameterSpec(128, iv));
        byte[] plain = cipher.doFinal(cipherText);
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(plain))) {
            if (input.readInt() != MAGIC || input.readInt() != VERSION) {
                throw new IllegalStateException("Unknown Shanocast bundle format");
            }
            long start = input.readLong();
            int window = input.readInt();
            int hash = input.readInt();
            int serial = input.readInt();
            boolean printable = input.readBoolean();
            byte[] keyDer = readField(input, 8192);
            byte[] authDer = readField(input, 8192);
            byte[] intermediateDer = readField(input, 8192);
            byte[] signatures = readField(input, 300000);
            if (input.available() != 0 || start != START_EPOCH_SECONDS
                    || window != WINDOW_SECONDS || signatures.length == 0
                    || signatures.length % SIGNATURE_BYTES != 0 || hash < 0 || hash > 1) {
                throw new IllegalStateException("Invalid stored Shanocast bundle metadata");
            }
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            X509Certificate auth = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(authDer));
            X509Certificate intermediate = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(intermediateDer));
            PrivateKey key = parseRsaPrivateKey(keyDer);
            return new Credentials(key, auth, intermediate, signatures,
                    start, window, hash, serial, printable);
        } finally {
            java.util.Arrays.fill(plain, (byte) 0);
        }
    }

    public static String status(Context context) {
        try {
            Credentials credentials = load(context);
            return credentials == null ? "DeviceAuth: Shanocast patch не импортирован"
                    : "DeviceAuth: " + credentials.summary();
        } catch (Exception error) {
            return "DeviceAuth: сохранённый Shanocast patch не прошёл проверку";
        }
    }

    private static void store(Context context, Credentials value) throws Exception {
        ByteArrayOutputStream plainBytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(plainBytes)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeLong(value.startEpochSeconds);
            output.writeInt(value.windowSeconds);
            output.writeInt(value.hashAlgorithm);
            output.writeInt(value.tlsCertificateSerial);
            output.writeBoolean(value.printableCommonName);
            writeField(output, encodeRsaPrivateKey(value.tlsPrivateKey));
            writeField(output, value.authCertificate.getEncoded());
            writeField(output, value.intermediateCertificate.getEncoded());
            writeField(output, value.signatures);
        }
        byte[] plain = plainBytes.toByteArray();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateStorageKey(context));
        byte[] iv = cipher.getIV();
        byte[] cipherText = cipher.doFinal(plain);
        File target = new File(context.getFilesDir(), FILE_NAME);
        File temporary = new File(context.getFilesDir(), FILE_NAME + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(iv);
            output.write(cipherText);
            output.getFD().sync();
        } finally {
            java.util.Arrays.fill(plain, (byte) 0);
        }
        if (target.exists() && !target.delete()) {
            temporary.delete();
            throw new IllegalStateException("Не удалось заменить сохранённый Shanocast bundle");
        }
        if (!temporary.renameTo(target)) {
            temporary.delete();
            throw new IllegalStateException("Не удалось сохранить Shanocast bundle");
        }
    }

    private static SecretKey getOrCreateStorageKey(Context context) throws Exception {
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

    private static byte[] readBounded(InputStream input, int maxBytes) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) throw new IllegalArgumentException("Patch больше допустимых 2 МБ");
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static byte[] parseArray(String patch, String name) {
        String[] lines = patch.split("\\r?\\n");
        Pattern declaration = Pattern.compile("^\\+static (?:const\\s+)?(?:unsigned char|uint8_t)\\s+"
                + Pattern.quote(name) + "\\[\\]\\s*=\\s*\\{$");
        boolean active = false;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Pattern hex = Pattern.compile("0x([0-9a-fA-F]{2})");
        for (String line : lines) {
            String trimmed = line.trim();
            if (!active && declaration.matcher(trimmed).matches()) {
                active = true;
                continue;
            }
            if (!active) continue;
            if (trimmed.equals("+};")) return output.toByteArray();
            if (!trimmed.startsWith("+")) continue;
            String added = trimmed.substring(1);
            Matcher matcher = hex.matcher(added);
            int parsed = 0;
            while (matcher.find()) {
                output.write(Integer.parseInt(matcher.group(1), 16));
                parsed++;
            }
            if (parsed == 0 && !added.trim().isEmpty()) {
                throw new IllegalArgumentException("Некорректная строка в массиве " + name);
            }
        }
        throw new IllegalArgumentException("Массив " + name + " отсутствует или оборван");
    }

    private static void requireDeclaredLength(String patch, String name, int actual) {
        Pattern pattern = Pattern.compile("(?m)^\\+unsigned int " + name
                + "_len\\s*=\\s*(\\d+)\\s*;");
        Matcher matcher = pattern.matcher(patch);
        if (!matcher.find() || Integer.parseInt(matcher.group(1)) != actual) {
            throw new IllegalArgumentException("Длина массива " + name + " не совпадает с объявленной");
        }
    }

    private static PrivateKey parseRsaPrivateKey(byte[] der) throws Exception {
        org.bouncycastle.asn1.pkcs.RSAPrivateKey rsa =
                org.bouncycastle.asn1.pkcs.RSAPrivateKey.getInstance(ASN1Primitive.fromByteArray(der));
        RSAPrivateCrtKeySpec spec = new RSAPrivateCrtKeySpec(rsa.getModulus(),
                rsa.getPublicExponent(), rsa.getPrivateExponent(), rsa.getPrime1(),
                rsa.getPrime2(), rsa.getExponent1(), rsa.getExponent2(), rsa.getCoefficient());
        return KeyFactory.getInstance("RSA").generatePrivate(spec);
    }

    private static byte[] encodeRsaPrivateKey(PrivateKey key) throws Exception {
        if (!(key instanceof RSAPrivateCrtKey)) throw new IllegalArgumentException("RSA CRT key required");
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) key;
        org.bouncycastle.asn1.pkcs.RSAPrivateKey value =
                new org.bouncycastle.asn1.pkcs.RSAPrivateKey(rsa.getModulus(),
                        rsa.getPublicExponent(), rsa.getPrivateExponent(), rsa.getPrimeP(),
                        rsa.getPrimeQ(), rsa.getPrimeExponentP(), rsa.getPrimeExponentQ(),
                        rsa.getCrtCoefficient());
        return value.getEncoded();
    }

    private static X509Certificate createTlsCertificate(PrivateKey privateKey, long start,
            int duration, int serial, boolean printable) throws Exception {
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) privateKey;
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(
                new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
        org.bouncycastle.asn1.ASN1Encodable commonName = printable
                ? new DERPrintableString(TLS_COMMON_NAME) : new DERUTF8String(TLS_COMMON_NAME);
        X500Name name = new X500Name(new RDN[]{new RDN(BCStyle.CN, commonName)});
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(serial), new Date(start * 1000L),
                new Date((start + duration) * 1000L), name, publicKey);
        // Shanocast's certificate_utils.cc patch comments out the keyUsage
        // extension and signs peer_certificate with SHA-1.
        ContentSigner signer = new JcaContentSignerBuilder("SHA1withRSA")
                .setProvider(BC).build(privateKey);
        return new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter()
                .setProvider(BC).getCertificate(builder.build(signer));
    }

    private static boolean verify(byte[] signature, byte[] signedData,
            PublicKey publicKey, int hashAlgorithm) throws Exception {
        Signature verifier = Signature.getInstance(hashAlgorithm == 0
                ? "SHA1withRSA" : "SHA256withRSA");
        verifier.initVerify(publicKey);
        verifier.update(signedData);
        return verifier.verify(signature);
    }

    private static byte[] signaturesAt(byte[] table, int index) {
        int offset = index * SIGNATURE_BYTES;
        if (offset < 0 || offset + SIGNATURE_BYTES > table.length) {
            throw new IllegalArgumentException("Signature index outside imported table");
        }
        return java.util.Arrays.copyOfRange(table, offset, offset + SIGNATURE_BYTES);
    }

    private static void writeField(DataOutputStream output, byte[] value) throws Exception {
        output.writeInt(value.length);
        output.write(value);
    }

    private static byte[] readField(DataInputStream input, int maxLength) throws Exception {
        int length = input.readInt();
        if (length < 1 || length > maxLength) throw new IllegalStateException("Invalid stored field length");
        byte[] result = new byte[length];
        input.readFully(result);
        return result;
    }

    private static void deleteLegacyPkcs12(Context context) {
        new File(context.getFilesDir(), "cast-device-auth.p12").delete();
        context.getSharedPreferences("cast_device_auth", Context.MODE_PRIVATE).edit().clear().apply();
    }

    private ShanocastPatchBundle() { }
}
