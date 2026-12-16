package com.api.decouper.util;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * api参数加密工具
 *
 * @author typhoon
 * @since 2025-12-18 15:45 Thursday
 */
public class SignatureUtil {

    /**
     * 生成RSA SHA256签名
     * @param jsonBody 待签名的JSON字符串
     * @param privateKeyString 私钥字符串（Base64编码，去除头尾和换行）
     * @return Base64编码的签名字符串
     */
    public static String generateSignature(String jsonBody, String privateKeyString) {
        try {
            // 清理私钥字符串，移除头尾标识和空白字符
            String cleanKey = privateKeyString
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replace("-----BEGIN RSA PRIVATE KEY-----", "")
                    .replace("-----END RSA PRIVATE KEY-----", "")
                    .replaceAll("\\s+", "");

            // 解码私钥
            byte[] keyBytes = Base64.getDecoder().decode(cleanKey);
            PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(keyBytes);
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            PrivateKey privateKey = keyFactory.generatePrivate(keySpec);

            // 生成签名
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(jsonBody.getBytes("UTF-8"));
            byte[] signBytes = signature.sign();

            return Base64.getEncoder().encodeToString(signBytes);
        } catch (Exception e) {
            throw new RuntimeException("签名生成失败: " + e.getMessage(), e);
        }
    }
}
