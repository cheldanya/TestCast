package io.github.cheldanya.testcast.cast;

import android.content.Context;
import android.util.Log;

import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Keeps the TLS identity separate from DeviceAuth. An optional imported
 * Shanocast patch supplies a date-windowed TLS identity and precomputed
 * DeviceAuth signatures; without it the app uses its local fallback identity.
 */
public final class CastTlsIdentity {
    private static final String TAG = "TestCast/TLS";
    private static final String STORE_FILE = "cast-identity.p12";
    private static final char[] STORE_PASSWORD = "testcast-local-identity".toCharArray();
    private static final String IDENTITY_ALIAS = "testcast-tls";
    private static final String LEGACY_ALIAS = "testcast-receiver";
    private static final String OLD_EXTRA_AUTH_ALIAS = "testcast-device-auth";
    private static final long CERTIFICATE_LIFETIME_MS = 48L * 60L * 60L * 1000L;
    private static final long RENEW_BEFORE_MS = 6L * 60L * 60L * 1000L;
    private static final BouncyCastleProvider BC = new BouncyCastleProvider();

    public static final class Identity {
        public final PrivateKey privateKey;
        public final X509Certificate certificate;
        public final List<X509Certificate> certificateChain;
        private final PrivateKey deviceAuthPrivateKey;
        private final X509Certificate deviceAuthCertificate;
        private final List<X509Certificate> deviceAuthChain;
        private final boolean importedDeviceAuth;
        private final ShanocastPatchBundle.Credentials shanocast;
        private final int shanocastWindowIndex;

        Identity(PrivateKey privateKey, X509Certificate certificate,
                 List<X509Certificate> certificateChain,
                 PrivateKey deviceAuthPrivateKey, X509Certificate deviceAuthCertificate,
                 List<X509Certificate> deviceAuthChain, boolean importedDeviceAuth,
                 ShanocastPatchBundle.Credentials shanocast, int shanocastWindowIndex) {
            this.privateKey = privateKey;
            this.certificate = certificate;
            this.certificateChain = certificateChain;
            this.deviceAuthPrivateKey = deviceAuthPrivateKey;
            this.deviceAuthCertificate = deviceAuthCertificate;
            this.deviceAuthChain = deviceAuthChain;
            this.importedDeviceAuth = importedDeviceAuth;
            this.shanocast = shanocast;
            this.shanocastWindowIndex = shanocastWindowIndex;
        }

        public SSLContext createSslContext() throws Exception {
            java.security.KeyStore tlsStore = java.security.KeyStore.getInstance("PKCS12");
            tlsStore.load(null, STORE_PASSWORD);
            Certificate[] chain = new Certificate[certificateChain.size()];
            for (int i = 0; i < certificateChain.size(); i++) chain[i] = certificateChain.get(i);
            tlsStore.setKeyEntry(IDENTITY_ALIAS, privateKey, STORE_PASSWORD, chain);
            KeyManagerFactory managers =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(tlsStore, STORE_PASSWORD);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, new SecureRandom());
            return context;
        }

        public byte[] signChallenge(byte[] senderNonce, int hashAlgorithm,
                                    int signatureAlgorithm) throws Exception {
            byte[] nonce = senderNonce == null ? new byte[0] : senderNonce;
            byte[] certificateBytes = certificate.getEncoded();
            byte[] signedData = new byte[nonce.length + certificateBytes.length];
            System.arraycopy(nonce, 0, signedData, 0, nonce.length);
            System.arraycopy(certificateBytes, 0, signedData, nonce.length, certificateBytes.length);

            final String digest;
            final int digestLength;
            final MGF1ParameterSpec mgfDigest;
            if (hashAlgorithm == 0) {
                digest = "SHA-1"; digestLength = 20; mgfDigest = MGF1ParameterSpec.SHA1;
            } else if (hashAlgorithm == 1) {
                digest = "SHA-256"; digestLength = 32; mgfDigest = MGF1ParameterSpec.SHA256;
            } else {
                throw new IllegalArgumentException("Unsupported Cast hash algorithm: " + hashAlgorithm);
            }
            final Signature signer;
            if (signatureAlgorithm == 1) {
                signer = Signature.getInstance("SHA" + (hashAlgorithm == 0 ? "1" : "256") + "withRSA");
            } else if (signatureAlgorithm == 2) {
                signer = Signature.getInstance("RSASSA-PSS");
                signer.setParameter(new PSSParameterSpec(digest, "MGF1", mgfDigest, digestLength, 1));
            } else {
                throw new IllegalArgumentException("Unsupported Cast signature algorithm: " + signatureAlgorithm);
            }
            signer.initSign(deviceAuthPrivateKey);
            signer.update(signedData);
            return signer.sign();
        }

        public boolean isShanocastWindowStale() {
            return shanocast != null && shanocast.currentIndex() != shanocastWindowIndex;
        }

        public int shanocastWindowIndexForLog() {
            return shanocastWindowIndex;
        }

        public byte[] createDeviceAuthResponse(byte[] challengePayload) throws Exception {
            byte[] payload = challengePayload == null ? new byte[0] : challengePayload;
            byte[] challengeBytes;
            if (payload.length == 0) {
                challengeBytes = new byte[0];
            } else {
                CastProto.Message envelope;
                try { envelope = CastProto.parse(payload); }
                catch (java.io.IOException malformed) {
                    throw new java.io.IOException("Malformed DeviceAuthMessage envelope ("
                            + payload.length + " bytes)", malformed);
                }
                challengeBytes = envelope.bytes(1);
                if (challengeBytes.length == 0 && envelope.bytes(2).length > 0) {
                    throw new IllegalArgumentException(
                            "DeviceAuthMessage contains a response, not a challenge");
                }
            }

            CastProto.Message challenge = challengeBytes.length == 0
                    ? CastProto.message() : CastProto.parse(challengeBytes);
            byte[] nonce = challenge.bytes(2);
            int signatureAlgorithm = (int) challenge.number(1, 1);
            boolean hashAlgorithmSpecified = challenge.hasField(3);
            // Empty legacy challenges omit hash_algorithm. Shanocast's precomputed
            // signatures are SHA-256, so declare that verified digest in the response
            // instead of silently inheriting proto2's SHA-1 default.
            int hashAlgorithm = (int) challenge.number(3,
                    shanocast != null ? shanocast.hashAlgorithm : 0);
            final byte[] signature;
            if (shanocast != null) {
                // Shanocast deliberately ignores sender_nonce and returns its
                // precomputed signature over the active TLS certificate only.
                // This mirrors its compatibility behavior for senders that require
                // a nonce but accept the corresponding nonce-less AuthResponse.
                if (nonce.length != 0) {
                    Log.i(TAG, "Ignoring sender_nonce for imported Shanocast DeviceAuth profile"
                            + " (bytes=" + nonce.length + ")");
                }
                if (signatureAlgorithm != 0 && signatureAlgorithm != 1) {
                    throw new IllegalArgumentException(
                            "Imported Shanocast table supports RSA PKCS#1 v1.5 only");
                }
                if (hashAlgorithmSpecified && hashAlgorithm != shanocast.hashAlgorithm) {
                    throw new IllegalArgumentException(
                            "Sender hash algorithm does not match the imported Shanocast table");
                }
                if (!hashAlgorithmSpecified) {
                    Log.i(TAG, "DeviceAuth challenge omitted hash_algorithm; "
                            + "using imported profile hashAlgorithm=" + shanocast.hashAlgorithm);
                }
                signature = shanocast.signatureForWindow(shanocastWindowIndex);
            } else {
                signature = signChallenge(nonce, hashAlgorithm, signatureAlgorithm);
            }

            CastProto.Message authResponse = CastProto.message();
            authResponse.addBytes(1, signature);
            authResponse.addBytes(2, deviceAuthCertificate.getEncoded());
            // DeviceAuthResponse.intermediate_certificate is repeated field 3.
            for (int i = 1; i < deviceAuthChain.size(); i++) {
                authResponse.addBytes(3, deviceAuthChain.get(i).getEncoded());
            }
            authResponse.addNumber(4, shanocast != null ? 1 : signatureAlgorithm);
            // Shanocast's precomputed signatures cover the active TLS certificate
            // only. Its compatibility response intentionally omits sender_nonce.
            if (shanocast == null && nonce.length > 0) {
                authResponse.addBytes(5, nonce);
            }
            authResponse.addNumber(6, hashAlgorithm);

            CastProto.Message result = CastProto.message();
            result.addBytes(2, CastProto.encode(authResponse));
            Log.i(TAG, "DeviceAuth response: signatureBytes=" + signature.length
                    + " leafCertificateBytes=" + deviceAuthCertificate.getEncoded().length
                    + " intermediateCertificates=" + Math.max(0, deviceAuthChain.size() - 1)
                    + " credentialSource=" + (shanocast != null ? "SHANOCAST_PRECOMPUTED"
                    : importedDeviceAuth ? "IMPORTED" : "LOCAL_FALLBACK")
                    + " signatureAlgorithm=" + signatureAlgorithm
                    + " hashAlgorithm=" + hashAlgorithm);
            return CastProto.encode(result);
        }
    }

    private static final class KeyEntry {
        final PrivateKey key;
        final X509Certificate certificate;
        final List<X509Certificate> chain;
        final boolean changed;

        KeyEntry(PrivateKey key, X509Certificate certificate,
                 List<X509Certificate> chain, boolean changed) {
            this.key = key;
            this.certificate = certificate;
            this.chain = chain;
            this.changed = changed;
        }
    }

    public static Identity loadOrCreate(Context context, String deviceName) throws Exception {
        try {
            ShanocastPatchBundle.Credentials imported = ShanocastPatchBundle.load(context);
            if (imported != null && imported.isCurrentWindowAvailable()) {
                X509Certificate tlsCertificate = imported.createCurrentTlsCertificate();
                tlsCertificate.checkValidity();
                tlsCertificate.verify(tlsCertificate.getPublicKey());
                int index = imported.currentIndex();
                byte[] sample = imported.signatureForCurrentWindow();
                Signature verifier = Signature.getInstance(imported.hashAlgorithm == 0
                        ? "SHA1withRSA" : "SHA256withRSA");
                verifier.initVerify(imported.authCertificate.getPublicKey());
                verifier.update(tlsCertificate.getEncoded());
                if (!verifier.verify(sample)) {
                    throw new IllegalStateException("Current precomputed signature does not match the active TLS certificate");
                }
                List<X509Certificate> tlsChain = new ArrayList<>();
                tlsChain.add(tlsCertificate);
                List<X509Certificate> authChain = new ArrayList<>();
                authChain.add(imported.authCertificate);
                authChain.add(imported.intermediateCertificate);
                Log.i(TAG, "Using imported Shanocast profile: window=" + (index + 1)
                        + "/" + imported.signatureCount()
                        + " hashAlgorithm=" + imported.hashAlgorithm
                        + " tlsSerial=" + imported.tlsCertificateSerial
                        + " tlsSubject=" + tlsCertificate.getSubjectX500Principal());
                return new Identity(imported.tlsPrivateKey, tlsCertificate, tlsChain,
                        null, imported.authCertificate, authChain, true, imported, index);
            } else if (imported != null) {
                Log.w(TAG, "Imported Shanocast date table does not cover the current time; using local identity");
            }
        } catch (Exception invalidShanocast) {
            Log.e(TAG, "Imported Shanocast profile unavailable; using local identity",
                    invalidShanocast);
        }

        File file = new File(context.getFilesDir(), STORE_FILE);
        java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
        if (file.isFile()) {
            try (FileInputStream input = new FileInputStream(file)) {
                store.load(input, STORE_PASSWORD);
            } catch (Exception corrupt) {
                Log.e(TAG, "Identity store unreadable; creating fresh local store", corrupt);
                File preserved = new File(context.getFilesDir(),
                        STORE_FILE + ".corrupt-" + System.currentTimeMillis());
                if (file.renameTo(preserved)) Log.w(TAG, "Preserved old store as " + preserved.getName());
                store = java.security.KeyStore.getInstance("PKCS12");
                store.load(null, STORE_PASSWORD);
            }
        } else {
            store.load(null, STORE_PASSWORD);
        }

        // Preserve the key created before alpha14. Migrate the alpha14 TLS alias
        // if present; never generate a second key for DeviceAuth.
        if (!store.isKeyEntry(IDENTITY_ALIAS) && store.isKeyEntry(LEGACY_ALIAS)) {
            PrivateKey oldKey = (PrivateKey) store.getKey(LEGACY_ALIAS, STORE_PASSWORD);
            Certificate[] oldChain = store.getCertificateChain(LEGACY_ALIAS);
            if (oldKey != null && oldChain != null && oldChain.length > 0) {
                store.setKeyEntry(IDENTITY_ALIAS, oldKey, STORE_PASSWORD, oldChain);
                Log.i(TAG, "Migrated the legacy Cast RSA key and certificate chain");
            }
        }

        String name = deviceName == null || deviceName.trim().isEmpty()
                ? "TestCast" : deviceName.trim();
        KeyEntry entry = loadOrCreateEntry(store, IDENTITY_ALIAS, name);
        // Remove the unused legacy alias from the earlier local-identity experiment.
        // Optional Shanocast profile is stored separately in encrypted app-private storage.
        if (store.containsAlias(OLD_EXTRA_AUTH_ALIAS)) {
            store.deleteEntry(OLD_EXTRA_AUTH_ALIAS);
            Log.i(TAG, "Removed obsolete legacy DeviceAuth alias");
            entry = new KeyEntry(entry.key, entry.certificate, entry.chain, true);
        }
        if (entry.changed || !file.isFile()) {
            try (FileOutputStream output = new FileOutputStream(file)) {
                store.store(output, STORE_PASSWORD);
            }
        }

        Log.i(TAG, "Cast TLS identity ready: rsaAlgorithm=" + entry.key.getAlgorithm()
                + " rsaBits=" + rsaBits(entry.key)
                + " certificateFingerprint=" + fingerprint(entry.certificate)
                + " certificateSubject=" + entry.certificate.getSubjectX500Principal()
                + " certificateIssuer=" + entry.certificate.getIssuerX500Principal()
                + " notBefore=" + entry.certificate.getNotBefore()
                + " notAfter=" + entry.certificate.getNotAfter()
                + " chainLength=" + entry.chain.size()
                + " deviceAuthSource=LOCAL_FALLBACK");
        return new Identity(entry.key, entry.certificate, entry.chain,
                entry.key, entry.certificate, entry.chain, false, null, -1);
    }

    private static KeyEntry loadOrCreateEntry(java.security.KeyStore store, String alias,
                                               String commonName) throws Exception {
        PrivateKey key = store.isKeyEntry(alias)
                ? (PrivateKey) store.getKey(alias, STORE_PASSWORD) : null;
        Certificate[] savedChain = store.isKeyEntry(alias) ? store.getCertificateChain(alias) : null;
        X509Certificate certificate = savedChain != null && savedChain.length > 0
                && savedChain[0] instanceof X509Certificate
                ? (X509Certificate) savedChain[0] : null;
        boolean changed = false;
        if (key == null || certificate == null) {
            KeyPair pair = generateRsaKeyPair();
            key = pair.getPrivate();
            certificate = createCertificate(pair.getPublic(), key, commonName);
            savedChain = new Certificate[]{certificate};
            changed = true;
            Log.i(TAG, "Generated persistent RSA key and initial local X.509 template");
        } else {
            boolean renew = certificate.getNotAfter().getTime() - System.currentTimeMillis()
                    < RENEW_BEFORE_MS;
            try { certificate.checkValidity(); }
            catch (Exception expired) { renew = true; }
            if (renew) {
                certificate = renewCertificate(certificate, key, certificate.getPublicKey(), commonName);
                if (savedChain == null || savedChain.length == 0) {
                    savedChain = new Certificate[]{certificate};
                } else {
                    savedChain[0] = certificate;
                }
                changed = true;
                Log.i(TAG, "Renewed X.509 template using the same stored RSA private key");
            }
        }

        List<X509Certificate> chain = new ArrayList<>();
        if (savedChain != null) {
            for (Certificate item : savedChain) {
                if (item instanceof X509Certificate) chain.add((X509Certificate) item);
            }
        }
        if (chain.isEmpty()) chain.add(certificate);
        if (changed) {
            Certificate[] persistedChain = chain.toArray(new Certificate[0]);
            store.setKeyEntry(alias, key, STORE_PASSWORD, persistedChain);
        }
        return new KeyEntry(key, certificate, chain, changed);
    }

    private static KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, new SecureRandom());
        return generator.generateKeyPair();
    }

    private static X509Certificate createCertificate(PublicKey publicKey, PrivateKey privateKey,
                                                       String commonName) throws Exception {
        long now = System.currentTimeMillis();
        X500Name subject = new X500Name("CN=" + safeCommonName(commonName));
        BigInteger serial = new BigInteger(159, new SecureRandom()).abs().add(BigInteger.ONE);
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject, serial, new Date(now - 5L * 60L * 1000L),
                new Date(now + CERTIFICATE_LIFETIME_MS), subject, publicKey);
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        builder.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
        builder.addExtension(Extension.subjectKeyIdentifier, false,
                utils.createSubjectKeyIdentifier(publicKey));
        builder.addExtension(Extension.authorityKeyIdentifier, false,
                utils.createAuthorityKeyIdentifier(publicKey));
        return signCertificate(builder, privateKey);
    }

    /**
     * Reissues the existing certificate template, preserving subject, issuer,
     * serial, extensions and RSA key, following the reference identity lifecycle.
     */
    private static X509Certificate renewCertificate(X509Certificate current,
                                                      PrivateKey privateKey,
                                                      PublicKey publicKey,
                                                      String commonName) throws Exception {
        X509CertificateHolder template = new X509CertificateHolder(current.getEncoded());
        long now = System.currentTimeMillis();
        X500Name subject = template.getSubject();
        X500Name issuer = template.getIssuer();
        if (subject == null || issuer == null) {
            subject = new X500Name("CN=" + safeCommonName(commonName));
            issuer = subject;
        }
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                issuer, template.getSerialNumber(),
                new Date(now - 5L * 60L * 1000L),
                new Date(now + CERTIFICATE_LIFETIME_MS), subject, publicKey);
        if (template.getExtensions() != null) {
            for (ASN1ObjectIdentifier oid : template.getExtensions().getExtensionOIDs()) {
                Extension extension = template.getExtensions().getExtension(oid);
                builder.addExtension(oid, extension.isCritical(),
                        extension.getExtnValue().getOctets());
            }
        }
        return signCertificate(builder, privateKey);
    }

    private static X509Certificate signCertificate(JcaX509v3CertificateBuilder builder,
                                                    PrivateKey key) throws Exception {
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").setProvider(BC).build(key);
        return new JcaX509CertificateConverter().setProvider(BC)
                .getCertificate(builder.build(signer));
    }

    private static String safeCommonName(String value) {
        String safe = value == null ? "TestCast" : value.replaceAll("[^A-Za-z0-9 ._-]", "");
        if (safe.length() > 48) safe = safe.substring(0, 48);
        return safe.isEmpty() ? "TestCast" : safe;
    }

    private static int rsaBits(PrivateKey key) {
        if (key instanceof java.security.interfaces.RSAKey) {
            return ((java.security.interfaces.RSAKey) key).getModulus().bitLength();
        }
        return -1;
    }

    private static String fingerprint(X509Certificate certificate) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        StringBuilder text = new StringBuilder(digest.length * 3);
        for (byte value : digest) {
            if (text.length() > 0) text.append(':');
            text.append(String.format(java.util.Locale.US, "%02X", value & 0xff));
        }
        return text.toString();
    }

    private CastTlsIdentity() { }
}
