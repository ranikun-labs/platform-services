package com.ranikunlabs.platform.documenthub.adapter.http;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 문서 제목으로 내려받을 파일 이름을 만든다. 제목은 사용자가 정하므로 헤더와 파일 경로에 안전한 글자만 남긴다. */
final class DownloadFileName {

    private static final String EXTENSION = ".md";
    private static final String FALLBACK = "document";
    /** 흔한 파일 시스템의 이름 한도 255바이트에 확장자와 "(1)" 같은 꼬리가 들어갈 자리를 남긴다. */
    private static final int MAX_STEM_BYTES = 200;
    /** 제어문자, 글자 방향을 뒤집는 문자 같은 서식 문자, 줄 구분, 경로와 Windows 금지 문자. */
    private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}/\\\\:*?\"<>|]+");
    private static final Pattern EDGES = Pattern.compile("^[.\\s]+|[.\\s]+$", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern WINDOWS_DEVICE =
            Pattern.compile("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?");

    private DownloadFileName() {
    }

    /** 항상 내려받기로 처리한다. 한글 이름은 RFC 5987로 적고, 이를 모르는 앱에는 고정 이름을 준다. */
    static String contentDisposition(String title) {
        String encoded = URLEncoder.encode(of(title), StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A");
        return "attachment; filename=\"" + FALLBACK + EXTENSION + "\"; filename*=UTF-8''" + encoded;
    }

    static String of(String title) {
        String stem = trimEdges(UNSAFE.matcher(title).replaceAll(" "));
        int beforeExtension = stem.length() - EXTENSION.length();
        if (stem.regionMatches(true, beforeExtension, EXTENSION, 0, EXTENSION.length())) {
            stem = stem.substring(0, beforeExtension);
        }
        stem = trimEdges(truncate(stem));
        if (stem.isEmpty()) {
            stem = FALLBACK;
        } else if (WINDOWS_DEVICE.matcher(stem).matches()) {
            stem = "_" + stem;
        }
        return stem + EXTENSION;
    }

    private static String trimEdges(String text) {
        return EDGES.matcher(text).replaceAll("");
    }

    /** 글자 중간에서 자르지 않는다. */
    private static String truncate(String text) {
        int bytes = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            bytes += codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
            if (bytes > MAX_STEM_BYTES) {
                return text.substring(0, i);
            }
            i += Character.charCount(codePoint);
        }
        return text;
    }
}
