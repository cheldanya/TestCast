package io.github.cheldanya.testcast.cast;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.Key;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

import java.security.KeyStore;

/**
 * Imports an externally provisioned Cast DeviceAuth PKCS#12 bundle.
 * The imported private key and its certificate chain stay in app-private storage.
 * This class validates integrity and key/certificate matching; it does not claim
 * that an otherwise valid chain is trusted by Google Cast.
 */
public final class CastDeviceAuthBundle {
    private static final String FILE_NAME = "cast-device-auth.p12";
    private static final String PREFS = "cast_device_auth";
    private static final String PASSWORD_KEY = "store_password";
    private static final String ALIAS = "device-auth";
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final class Credentials {
        public final PrivateKey privateKey;
        public final X509Certificate certificate;
        public final List<X509Certificate> chain;
        public final int rsaBits;

        Credentials(PrivateKey key, X509Certificate leaf, List<X509Certificate> chain) {
            this.privateKey = key;
            this.certificate = leaf;
            this.chain = chain;
            this.rsaBits = key instanceof java.security.interfaces.RSAKey
                    ? ((java.security.interfaces.RSAKey) key).getModulus().bitLength() : -1;
        }
    }

    public static final class ImportResult {
        public final String subject;
        public final String issuer;
        public final int rsaBits;
        public final int chainLength;
        public final String notAfter;

        ImportResult(Credentials credentials) {
            subject = credentials.certificate.getSubjectX500Principal().getName();
            issuer = credentials.certificate.getIssuerX500Principal().getName();
            rsaBits = credentials.rsaBits;
            chainLength = credentials.chain.size();
            notAfter = credentials.certificate.getNotAfter().toString();
        }

        public String summary() {
            return "Ключ совпадает с сертификатом · RSA " + rsaBits + " бит · цепочка "
                    + chainLength + " сертификат(ов) · до " + notAfter
                    + ". Доверие Google Cast отдельно не подтверждено.";
        }
    }

    public static ImportResult importFromUri(Context context, Uri uri, String sourcePassword)
            throws Exception {
        if (uri == null) throw new IllegalArgumentException("Файл не выбран");
        char[] sourcePass = sourcePassword == null ? new char[0] : sourcePassword.toCharArray();
        KeyStore source = KeyStore.getInstance("PKCS12");
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IllegalArgumentException("Не удалось открыть файл");
            source.load(input, sourcePass);
        } finally {
            java.util.Arrays.fill(sourcePass, '\0');
        }

        String selectedAlias = null;
        Enumeration<String> aliases = source.aliases();
        while (aliases.hasMoreElements()) {
            String candidate = aliases.nextElement();
            if (source.isKeyEntry(candidate)) {
                selectedAlias = candidate;
                break;
            }
        }
        if (selectedAlias == null) {
            throw new IllegalArgumentException("В PKCS#12 не найден закрытый ключ");
        }

        char[] sourceKeyPassword = sourcePassword == null
                ? new char[0] : sourcePassword.toCharArray();
        Key imported;
        try {
            imported = source.getKey(selectedAlias, sourceKeyPassword);
        } finally {
            java.util.Arrays.fill(sourceKeyPassword, '\\0');
        }
        if (!(imported instanceof PrivateKey)) {
            throw new IllegalArgumentException("Запись не содержит закрытый ключ");
        }
        Certificate[] rawChain = source.getCertificateChain(selectedAlias);
        if (rawChain == null || rawChain.length == 0
                || !(rawChain[0] instanceof X509Certificate)) {
            throw new IllegalArgumentException("В файле отсутствует X.509 сертификат ключа");
        }

        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate item : rawChain) {
            if (!(item instanceof X509Certificate)) {
                throw new IllegalArgumentException("Цепочка содержит не X.509 сертификат");
            }
            chain.add((X509Certificate) item);
        }
        Credentials credentials = validate((PrivateKey) imported, chain);

        String storePassword = randomPassword();
        KeyStore destination = KeyStore.getInstance("PKCS12");
        destination.load(null, storePassword.toCharArray());
        destination.setKeyEntry(ALIAS, credentials.privateKey, storePassword.toCharArray(),
                credentials.chain.toArray(new Certificate[0]));

        File target = new File(context.getFilesDir(), FILE_NAME);
        File temporary = new File(context.getFilesDir(), FILE_NAME + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            destination.store(output, storePassword.toCharArray());
            output.getFD().sync();
        }
        if (target.exists() && !target.delete()) {
            temporary.delete();
            throw new IllegalStateException("Не удалось заменить предыдущий DeviceAuth файл");
        }
        if (!temporary.renameTo(target)) {
            temporary.delete();
            throw new IllegalStateException("Не удалось сохранить DeviceAuth файл");
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(PASSWORD_KEY, storePassword).commit();
        return new ImportResult(credentials);
    }

    public static Credentials load(Context context) throws Exception {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String password = prefs.getString(PASSWORD_KEY, null);
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (password == null || !file.isFile()) return null;

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream input = new FileInputStream(file)) {
            store.load(input, password.toCharArray());
        }
        if (!store.isKeyEntry(ALIAS)) throw new IllegalStateException("DeviceAuth key entry missing");
        Key key = store.getKey(ALIAS, password.toCharArray());
        Certificate[] rawChain = store.getCertificateChain(ALIAS);
        if (!(key instanceof PrivateKey) || rawChain == null || rawChain.length == 0) {
            throw new IllegalStateException("DeviceAuth key or certificate chain missing");
        }
        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate item : rawChain) {
            if (!(item instanceof X509Certificate)) throw new IllegalStateException("Invalid certificate type");
            chain.add((X509Certificate) item);
        }
        return validate((PrivateKey) key, chain);
    }

    public static String status(Context context) {
        try {
            Credentials credentials = load(context);
            if (credentials == null) return "DeviceAuth: импортированный комплект не установлен";
            return "DeviceAuth: импортирован · RSA " + credentials.rsaBits + " бит · цепочка "
                    + credentials.chain.size() + " сертификат(ов)";
        } catch (Exception error) {
            return "DeviceAuth: ошибка проверки сохранённого комплекта";
        }
    }

    private static Credentials validate(PrivateKey key, List<X509Certificate> chain)
            throws Exception {
        if (!"RSA".equalsIgnoreCase(key.getAlgorithm())) {
            throw new IllegalArgumentException("Для Cast DeviceAuth требуется RSA private key");
        }
        if (!(key instanceof java.security.interfaces.RSAKey)
                || ((java.security.interfaces.RSAKey) key).getModulus().bitLength() < 2048) {
            throw new IllegalArgumentException("RSA ключ короче 2048 бит");
        }
        X509Certificate leaf = chain.get(0);
        leaf.checkValidity();
        if (!"RSA".equalsIgnoreCase(leaf.getPublicKey().getAlgorithm())) {
            throw new IllegalArgumentException("Публичный ключ сертификата не RSA");
        }
        if (leaf.getKeyUsage() != null && leaf.getKeyUsage().length > 0
                && !leaf.getKeyUsage()[0]) {
            throw new IllegalArgumentException("Сертификат не разрешает digitalSignature");
        }

        byte[] probe = new byte[32];
        RANDOM.nextBytes(probe);
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key);
        signer.update(probe);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(leaf.getPublicKey());
        verifier.update(probe);
        if (!verifier.verify(signature)) {
            throw new IllegalArgumentException("Private key не соответствует leaf-сертификату");
        }

        for (int i = 0; i < chain.size(); i++) {
            X509Certificate current = chain.get(i);
            current.checkValidity();
            if (i + 1 < chain.size()) {
                X509Certificate issuer = chain.get(i + 1);
                if (!current.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())) {
                    throw new IllegalArgumentException("Нарушен порядок сертификатов в цепочке");
                }
                current.verify(issuer.getPublicKey());
            }
        }
        return new Credentials(key, leaf, new ArrayList<>(chain));
    }

    private static String randomPassword() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    private CastDeviceAuthBundle() { }
}
