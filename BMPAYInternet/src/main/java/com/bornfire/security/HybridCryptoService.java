package com.bornfire.security;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

import javax.annotation.PostConstruct;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/**
 * Provides hybrid payload encryption using RSA-2048 (OAEP SHA-256) to wrap a
 * per-request random AES-256-GCM session key.
 *
 * The RSA private key is loaded from a bundled classpath PKCS12 keystore
 * (e.g., classpath:hybrid_rsa.p12) or external file/PEM path — no server shell
 * commands or runtime key-exchange endpoint are required.
 * PSU_Device_ID is never used as a cryptographic key.
 */
@Service
public class HybridCryptoService {

    private static final Logger logger = LoggerFactory.getLogger(HybridCryptoService.class);

    public static final String CRYPTO_VERSION = "2";
    public static final String ALGORITHM_LABEL = "RSA-OAEP-256+AES-256-GCM";
    public static final int GCM_IV_LENGTH_BYTES = 12;
    public static final int GCM_TAG_LENGTH_BITS = 128;
    public static final int AES_KEY_LENGTH_BYTES = 32;

    private static final String RSA_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final OAEPParameterSpec OAEP_SHA256_SPEC = new OAEPParameterSpec(
            "SHA-256",
            "MGF1",
            MGF1ParameterSpec.SHA256,
            PSource.PSpecified.DEFAULT
    );

    private final SecureRandom secureRandom = new SecureRandom();

    @Value("${crypto.rsa.keystore-path:classpath:hybrid_rsa.p12}")
    private String keystorePath;

    @Value("${crypto.rsa.keystore-type:PKCS12}")
    private String keystoreType;

    @Value("${crypto.rsa.keystore-password:}")
    private String keystorePassword;

    @Value("${crypto.rsa.key-alias:bmpay-hybrid}")
    private String keyAlias;

    @Value("${crypto.rsa.key-password:}")
    private String keyPassword;

    @Value("${crypto.rsa.private-key-path:}")
    private String privateKeyPath;

    @Value("${crypto.rsa.public-key-path:}")
    private String publicKeyPath;

    private volatile PrivateKey privateKey;
    private volatile PublicKey publicKey;
    private volatile String keyId;

    @PostConstruct
    public void init() throws Exception {
        if (keystorePath != null && !keystorePath.trim().isEmpty()) {
            loadFromKeystore();
        } else if (privateKeyPath != null && !privateKeyPath.trim().isEmpty()
                && publicKeyPath != null && !publicKeyPath.trim().isEmpty()) {
            loadFromPemFiles();
        } else {
            throw new IllegalStateException(
                    "Hybrid crypto keystore is not configured. Set crypto.rsa.keystore-path and crypto.rsa.keystore-password.");
        }

        byte[] encodedPub = publicKey.getEncoded();
        this.keyId = computeKeyId(encodedPub);
        logger.info("HybridCryptoService initialized ({}, keyId={})", ALGORITHM_LABEL, keyId);
    }

    private void loadFromKeystore() throws Exception {
        if (keystorePassword == null || keystorePassword.isEmpty()) {
            throw new IllegalStateException(
                    "crypto.rsa.keystore-password (CRYPTO_RSA_KEYSTORE_PASSWORD) must be set when crypto.rsa.keystore-path is configured.");
        }
        KeyStore ks = KeyStore.getInstance(keystoreType);
        char[] ksPass = keystorePassword.toCharArray();
        String trimmedPath = keystorePath.trim();
        try (InputStream is = trimmedPath.startsWith("classpath:")
                ? new ClassPathResource(trimmedPath.substring("classpath:".length())).getInputStream()
                : new FileInputStream(trimmedPath)) {
            ks.load(is, ksPass);
        }
        char[] kPass = (keyPassword == null || keyPassword.isEmpty()) ? ksPass : keyPassword.toCharArray();
        Key key = ks.getKey(keyAlias, kPass);
        if (!(key instanceof PrivateKey)) {
            throw new IllegalStateException("Keystore alias does not contain a PrivateKey: " + keyAlias);
        }
        this.privateKey = (PrivateKey) key;
        this.publicKey = ks.getCertificate(keyAlias).getPublicKey();
        logger.info("Loaded RSA key pair from keystore ({}, alias={})", trimmedPath, keyAlias);
    }

    private void loadFromPemFiles() throws Exception {
        String privPem = new String(Files.readAllBytes(Paths.get(privateKeyPath)), StandardCharsets.UTF_8)
                .replaceAll("-----BEGIN (.*)-----", "")
                .replaceAll("-----END (.*)-----", "")
                .replaceAll("\\s+", "");
        String pubPem = new String(Files.readAllBytes(Paths.get(publicKeyPath)), StandardCharsets.UTF_8)
                .replaceAll("-----BEGIN (.*)-----", "")
                .replaceAll("-----END (.*)-----", "")
                .replaceAll("\\s+", "");

        KeyFactory kf = KeyFactory.getInstance("RSA");
        this.privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privPem)));
        this.publicKey = kf.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pubPem)));
        logger.info("Loaded RSA key pair from PEM files");
    }

    private String computeKeyId(byte[] encodedPubKey) throws Exception {
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] digest = sha256.digest(encodedPubKey);
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 8; i++) {
            sb.append(String.format("%02x", digest[i]));
        }
        return sb.toString();
    }

    public String getKeyId() {
        return keyId;
    }

    public PublicKey getPublicKey() {
        return publicKey;
    }

    /**
     * Unwraps the client-generated 256-bit AES session key using RSA-OAEP (SHA-256).
     */
    public byte[] unwrapAesKey(String wrappedKeyBase64) throws Exception {
        byte[] wrapped = Base64.getDecoder().decode(wrappedKeyBase64.trim());
        Cipher cipher = Cipher.getInstance(RSA_TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, privateKey, OAEP_SHA256_SPEC);
        byte[] aesKey = cipher.doFinal(wrapped);
        if (aesKey.length != AES_KEY_LENGTH_BYTES) {
            Arrays.fill(aesKey, (byte) 0);
            throw new IllegalArgumentException("Invalid AES key length");
        }
        return aesKey;
    }

    /**
     * Decrypts an AES-256-GCM payload with explicit IV and ciphertext+tag.
     */
    public byte[] decryptAesGcm(String ivBase64, String dataBase64, byte[] aesKey) throws Exception {
        byte[] iv = Base64.getDecoder().decode(ivBase64.trim());
        if (iv.length != GCM_IV_LENGTH_BYTES) {
            throw new IllegalArgumentException("Invalid GCM IV length");
        }
        byte[] cipherBytes = Base64.getDecoder().decode(dataBase64.trim());
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
        return cipher.doFinal(cipherBytes);
    }

    /**
     * Encrypts bytes using AES-256-GCM with a fresh random 12-byte IV.
     */
    public EncryptedEnvelope encryptAesGcm(byte[] plaintext, byte[] aesKey) throws Exception {
        byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
        secureRandom.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
        byte[] cipherBytes = cipher.doFinal(plaintext);
        return new EncryptedEnvelope(
                Base64.getEncoder().encodeToString(iv),
                Base64.getEncoder().encodeToString(cipherBytes)
        );
    }

    public static class EncryptedEnvelope {
        private String iv;
        private String data;

        public EncryptedEnvelope() {}

        public EncryptedEnvelope(String iv, String data) {
            this.iv = iv;
            this.data = data;
        }

        public String getIv() {
            return iv;
        }

        public void setIv(String iv) {
            this.iv = iv;
        }

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }
    }
}
