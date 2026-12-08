package com.shg.trip.shgtrip.global.llm;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 프롬프트 지문. 같은 공급자·모델이라도 지침이 바뀐 호출을 기록에서 가를 수 있게 한다. */
public final class LlmPrompts {

    private static final int VERSION_HEX_LENGTH = 12;

    private LlmPrompts() {
    }

    /** @return 글 내용의 SHA-256 앞 12자리. 글이 없으면 null */
    public static String version(String text) {
        if (text == null) return null;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, VERSION_HEX_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** classpath 프롬프트 파일의 지문. 파일을 읽지 못하면 null이다. */
    public static String versionOf(String classpathPath) {
        try {
            return version(new ClassPathResource(classpathPath).getContentAsString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }
}
