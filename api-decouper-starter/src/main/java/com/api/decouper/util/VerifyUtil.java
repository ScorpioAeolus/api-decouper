package com.api.decouper.util;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * api验签工具
 *
 * @author typhoon
 * @since 2025-12-18 15:45 Thursday
 */
public class VerifyUtil {

    /**
     * 验证RSA SHA256签名
     * @param jsonBody 待验签的JSON字符串
     * @param signatureString Base64编码的签名字符串
     * @param publicKeyString 公钥字符串（Base64编码，去除头尾和换行）
     * @return 验签是否通过
     */
    public static boolean verifySignature(String jsonBody, String signatureString, String publicKeyString) {
        try {
            // 清理公钥字符串，移除头尾标识和空白字符
            String cleanKey = publicKeyString
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");

            // 解码公钥
            byte[] keyBytes = Base64.getDecoder().decode(cleanKey);
            X509EncodedKeySpec keySpec = new X509EncodedKeySpec(keyBytes);
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            PublicKey publicKey = keyFactory.generatePublic(keySpec);

            // 解码签名
            byte[] signatureBytes = Base64.getDecoder().decode(signatureString);

            // 验证签名
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(publicKey);
            signature.update(jsonBody.getBytes("UTF-8"));

            return signature.verify(signatureBytes);
        } catch (Exception e) {
            System.err.println("验签失败: " + e.getMessage());
            return false;
        }
    }
}
