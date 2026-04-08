package com.fsad.backend.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import org.apache.commons.codec.binary.Base32;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;

@Service
public class MfaService {

    private static final String APP_NAME = "SAAMS";
    private static final int QR_SIZE = 300;
    private static final int TIME_STEP = 30; // 30 seconds for TOTP
    private static final int DIGITS = 6;

    @Value("${mfa.encryption.key}")
    private String encryptionKey;

    // ─── Secret Generation ─────────────────────────────────

    /**
     * Generates a new TOTP secret key (raw, unencrypted).
     */
    public String generateSecret() {
        byte[] secretBytes = new byte[20]; // 160 bits / 20 bytes for TOTP
        java.security.SecureRandom secureRandom = new java.security.SecureRandom();
        secureRandom.nextBytes(secretBytes);
        return Base64.getEncoder().encodeToString(secretBytes);
    }

    /**
     * Builds the otpauth:// URI for QR code / manual entry.
     */
    public String getOtpauthUrl(String userEmail, String rawSecret) {
        // Convert Base64 to Base32 for otpauth URI
        byte[] decodedSecret = Base64.getDecoder().decode(rawSecret);
        String base32Secret = new Base32().encodeToString(decodedSecret).replaceAll("=", "");
        
        return String.format(
            "otpauth://totp/%s:%s?secret=%s&issuer=%s&algorithm=SHA1&digits=%d&period=%d",
            APP_NAME, userEmail, base32Secret, APP_NAME, DIGITS, TIME_STEP
        );
    }

    /**
     * Generates a Base64-encoded PNG QR code image from an otpauth URL.
     */
    public String generateQrCodeBase64(String otpauthUrl) {
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 1);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");

            BitMatrix matrix = new MultiFormatWriter().encode(
                    otpauthUrl, BarcodeFormat.QR_CODE, QR_SIZE, QR_SIZE, hints);

            BufferedImage image = MatrixToImageWriter.toBufferedImage(matrix);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(image, "PNG", baos);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray());
        } catch (Exception e) {
            throw new RuntimeException("Failed to generate QR code: " + e.getMessage(), e);
        }
    }

    // ─── TOTP Verification ─────────────────────────────────

    /**
     * Verifies a 6-digit TOTP code against the encrypted secret.
     */
    public boolean verifyTotp(String encryptedSecret, String code) {
        try {
            String rawSecret = decryptSecret(encryptedSecret);
            byte[] decodedSecret = Base64.getDecoder().decode(rawSecret);
            
            int providedCode = Integer.parseInt(code.trim());
            
            // Check current time window (allow ±1 window for clock skew)
            long timeWindow = System.currentTimeMillis() / 1000 / TIME_STEP;
            
            for (int i = -1; i <= 1; i++) {
                int expectedCode = generateTotpCode(decodedSecret, timeWindow + i);
                if (expectedCode == providedCode) {
                    return true;
                }
            }
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }
    
    /**
     * Generates a TOTP code for a given time window.
     */
    private int generateTotpCode(byte[] secret, long timeWindow) {
        try {
            byte[] msg = new byte[8];
            for (int i = 7; i >= 0; i--) {
                msg[i] = (byte) (timeWindow & 0xff);
                timeWindow >>= 8;
            }
            
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            byte[] hash = mac.doFinal(msg);
            
            int offset = hash[hash.length - 1] & 0xf;
            long truncatedHash = 0;
            for (int i = 0; i < 4; i++) {
                truncatedHash <<= 8;
                truncatedHash |= (hash[offset + i] & 0xff);
            }
            
            truncatedHash &= 0x7fffffff;
            return (int) (truncatedHash % (int) Math.pow(10, DIGITS));
        } catch (Exception e) {
            return 0;
        }
    }

    // ─── AES Encryption / Decryption ───────────────────────

    /**
     * Encrypts a TOTP secret using AES-128 (derived from the 32-char key).
     */
    public String encryptSecret(String rawSecret) {
        try {
            SecretKeySpec keySpec = buildKeySpec();
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, keySpec);
            byte[] encrypted = cipher.doFinal(rawSecret.getBytes("UTF-8"));
            return Base64.getEncoder().encodeToString(encrypted);
        } catch (Exception e) {
            throw new RuntimeException("MFA secret encryption failed", e);
        }
    }

    /**
     * Decrypts a stored encrypted TOTP secret.
     */
    public String decryptSecret(String encryptedSecret) {
        try {
            SecretKeySpec keySpec = buildKeySpec();
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, keySpec);
            byte[] decoded = Base64.getDecoder().decode(encryptedSecret);
            return new String(cipher.doFinal(decoded), "UTF-8");
        } catch (Exception e) {
            throw new RuntimeException("MFA secret decryption failed", e);
        }
    }

    private SecretKeySpec buildKeySpec() {
        // Use exactly 16 bytes of the key for AES-128
        byte[] keyBytes = encryptionKey.substring(0, 16).getBytes();
        return new SecretKeySpec(keyBytes, "AES");
    }

    // ─── Role Helpers ──────────────────────────────────────

    /**
     * Returns true if the given role requires mandatory MFA.
     */
    public boolean isMfaMandatoryForRole(String role) {
        if (role == null) return false;
        String r = role.toUpperCase().replace("ROLE_", "");
        return r.equals("UNIVERSITY_ADMIN") || r.equals("SUPER_ADMIN") || r.equals("ADMIN");
    }
}
