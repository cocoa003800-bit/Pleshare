package dev.local.sharebridge.core;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class Crypto {
    private Crypto() {}

    public static final SecureRandom RNG = new SecureRandom();

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    public static byte[] sha256(byte[] d) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(d);
    }

    public static byte[] sha512(byte[] d) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-512").digest(d);
    }

    public static byte[] hmacSha256(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) mac.update(p);
        return mac.doFinal();
    }

    /** RFC 5869 HKDF-SHA256. */
    public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) throws GeneralSecurityException {
        byte[] prk = hmacSha256(salt, ikm);
        byte[] out = new byte[len];
        byte[] t = new byte[0];
        int pos = 0;
        for (int i = 1; pos < len; i++) {
            t = hmacSha256(prk, t, info, new byte[] {(byte) i});
            int n = Math.min(t.length, len - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    public static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    public static KeyPair newP256KeyPair() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), RNG);
        return g.generateKeyPair();
    }

    /** Serialized securemessage.GenericPublicKey for an EC P-256 key. */
    public static byte[] encodeGenericPublicKey(PublicKey pub) {
        ECPoint w = ((ECPublicKey) pub).getW();
        Pb.W ec = new Pb.W()
                .bytes(1, w.getAffineX().toByteArray())
                .bytes(2, w.getAffineY().toByteArray());
        return new Pb.W().varint(1, 1 /* EC_P256 */).msg(2, ec).toByteArray();
    }

    public static PublicKey decodeGenericPublicKey(byte[] data, PublicKey sameCurve) throws GeneralSecurityException {
        Pb.R r = new Pb.R(data);
        if (r.getInt(1, 0) != 1) throw new GeneralSecurityException("not an EC P-256 key");
        Pb.R ec = r.getMsg(2);
        if (ec == null) throw new GeneralSecurityException("missing EC key");
        BigInteger x = new BigInteger(1, ec.getBytes(1));
        BigInteger y = new BigInteger(1, ec.getBytes(2));
        ECParameterSpec params = ((ECPublicKey) sameCurve).getParams();
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), params));
    }

    public static byte[] ecdh(PrivateKey mine, PublicKey theirs) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(mine);
        ka.doPhase(theirs, true);
        byte[] s = ka.generateSecret();
        if (s.length > 32) s = Arrays.copyOfRange(s, s.length - 32, s.length);
        return s;
    }

    public static byte[] aesCbc(int mode, byte[] key, byte[] iv, byte[] data) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    /** The 4-digit confirmation code both sides display, derived from the UKEY2 auth string. */
    public static String pinCode(byte[] authString) {
        int hash = 0;
        int multiplier = 1;
        for (byte b : authString) {
            hash = (hash + b * multiplier) % 9973;
            multiplier = (multiplier * 31) % 9973;
        }
        return String.format("%04d", Math.abs(hash));
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x));
        return sb.toString();
    }
}
