package com.amosley.base;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The budget feed's encryption, with no Android parts (so it's testable on a desktop JVM).
 * The phone keeps a P-256 key pair; the scheduled Claude check encrypts each feed to the
 * public half with a fresh key pair of its own (ECDH), HKDF-SHA256 and AES-256-GCM.
 * The matching side is scripts/budget-feed.mjs.
 */
final class FeedCrypto {
    static final byte[] INFO = "BASE budget feed v1".getBytes(StandardCharsets.UTF_8);

    private FeedCrypto() {}

    /** {publicKey X.509 DER, privateKey PKCS#8 DER} */
    static byte[][] newKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        return new byte[][] { kp.getPublic().getEncoded(), kp.getPrivate().getEncoded() };
    }

    /** Short id of a public key, so a feed made for another key is recognised. */
    static String kid(byte[] publicDer) throws Exception {
        byte[] h = MessageDigest.getInstance("SHA-256").digest(publicDer);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 6; i++) s.append(String.format("%02x", h[i] & 0xff));
        return s.toString();
    }

    static byte[] decrypt(byte[] privateDer, byte[] ephemeralPublicDer, byte[] iv, byte[] ctAndTag) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(privateDer));
        PublicKey eph = kf.generatePublic(new X509EncodedKeySpec(ephemeralPublicDer));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(priv);
        ka.doPhase(eph, true);
        byte[] key = hkdf(ka.generateSecret(), new byte[32], INFO, 32);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return c.doFinal(ctAndTag);
    }

    /** RFC 5869, output up to one hash block (32 bytes). */
    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        byte[] t = mac.doFinal();
        byte[] out = new byte[len];
        System.arraycopy(t, 0, out, 0, len);
        return out;
    }
}
