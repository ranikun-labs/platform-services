package com.ranikunlabs.platform.identity.adapter.devai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.HtmlUtils;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.sesv2.model.Attachment;
import software.amazon.awssdk.services.sesv2.model.AttachmentContentDisposition;
import software.amazon.awssdk.services.sesv2.model.Body;
import software.amazon.awssdk.services.sesv2.model.Content;
import software.amazon.awssdk.services.sesv2.model.Message;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dev AI 메일 서식 하나(HTML, 같은 내용의 글자 본문, 필요하면 그림 하나). 만들 때 한 번 읽고 이후에는 파일을 다시 읽지 않는다.
 * AWS 클라이언트나 자격증명은 쓰지 않는다. 읽기와 채우기가 조금이라도 어긋나면 예외를 던지고, 어떻게 보낼지는 부른 쪽이 정한다.
 * 채운 본문은 저장하거나 로그에 남기지 않으며, 예외 메시지에도 값을 넣지 않는다.
 */
final class DevAiMailTemplate {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiMailTemplate.class);
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");
    private static final String DIRECTORY = "/devai-mail/";
    private static final Pattern PLACE = Pattern.compile("\\{\\{([A-Z_]+)}}");
    /** 한 줄짜리 값만 받는다(줄바꿈 같은 제어 문자는 본문 모양을 바꾼다). */
    private static final Pattern ONE_LINE = Pattern.compile("[^\\p{Cc}\\u2028\\u2029]+");

    private final String html;
    private final String text;
    private final Attachment image;

    DevAiMailTemplate(String html, String text, Attachment image) {
        this.html = html;
        this.text = text;
        this.image = image;
    }

    /** 그림 없는 서식({@code <name>.html}, {@code <name>.txt}). 글자 방식이거나 읽지 못하면 null이고, 그때는 글자 메일을 보낸다. */
    static DevAiMailTemplate loadOrNull(VerificationMailFormat format, String name) {
        if (format == VerificationMailFormat.TEXT) {
            return null;
        }
        try {
            return load(name + ".html", name + ".txt");
        } catch (RuntimeException failure) {
            LOG.warn("mail template is unusable, sending text mail ({})", failure.getClass().getSimpleName());
            return null;
        }
    }

    /** 보낼 한 통을 정한다. 서식이 없거나, 값 검사나 채우기가 실패하면 글자 메일이다. 발송 전에만 부른다. */
    static Message messageOrText(DevAiMailTemplate template, String subject, String text, Supplier<Map<String, String>> values) {
        if (template != null) {
            try {
                return template.fill(subject, values.get());
            } catch (RuntimeException failure) {
                LOG.warn("mail template could not be filled, sending text mail ({})", failure.getClass().getSimpleName());
            }
        }
        return Message.builder().subject(content(subject)).body(Body.builder().text(content(text)).build()).build();
    }

    static String code(String code) {
        return require(CODE.matcher(code).matches(), code);
    }

    static String minutes(long minutes) {
        return require(minutes > 0, Long.toString(minutes));
    }

    static String name(String name, int maxLength) {
        return require(!name.isBlank() && name.codePointCount(0, name.length()) <= maxLength, name);
    }

    private static String require(boolean valid, String value) {
        if (!valid) {
            throw new IllegalArgumentException("mail value does not fit the template");
        }
        return value;
    }

    /** 그림 없는 서식. */
    static DevAiMailTemplate load(String htmlFile, String textFile) {
        String html = utf8(htmlFile);
        if (html.contains("cid:")) {
            throw new IllegalStateException("mail template refers to an image that is not attached");
        }
        return new DevAiMailTemplate(html, utf8(textFile), null);
    }

    /** PNG 그림을 본문 안에 넣는 서식. {@code contentId}는 HTML의 {@code cid:} 이름과 같아야 그림이 보인다. */
    static DevAiMailTemplate load(String htmlFile, String textFile, String imageFile, String contentId) {
        String html = utf8(htmlFile);
        if (!html.contains("\"cid:" + contentId + "\"")) {
            throw new IllegalStateException("mail template does not refer to its image");
        }
        return new DevAiMailTemplate(html, utf8(textFile), Attachment.builder()
                .contentId(contentId)
                .fileName(imageFile)
                .contentType("image/png")
                .contentDisposition(AttachmentContentDisposition.INLINE)
                .rawContent(SdkBytes.fromByteArray(bytes(imageFile)))
                .build());
    }

    /** 자리와 값의 이름이 HTML과 글자 본문 양쪽에서 정확히 맞아야 한다. HTML에 넣는 값은 이스케이프한다. */
    Message fill(String subject, Map<String, String> values) {
        Message.Builder message = Message.builder()
                .subject(content(subject))
                .body(Body.builder()
                        .text(content(fillOne(text, values, UnaryOperator.identity())))
                        .html(content(fillOne(html, values, HtmlUtils::htmlEscape)))
                        .build());
        if (image != null) {
            message.attachments(image);
        }
        return message.build();
    }

    /** 모든 자리를 한 번에 바꾼다. 넣은 값 안의 자리 표시 글자는 다시 바뀌지 않고, 결과에 자리 표시 글자가 남으면 거부한다. */
    private static String fillOne(String template, Map<String, String> values, UnaryOperator<String> escape) {
        Set<String> used = new HashSet<>();
        String filled = PLACE.matcher(template).replaceAll(place -> {
            String value = values.get(place.group(1));
            if (value == null || !ONE_LINE.matcher(value).matches()) {
                throw new IllegalArgumentException("mail template cannot be filled: " + place.group(1));
            }
            used.add(place.group(1));
            return Matcher.quoteReplacement(escape.apply(value));
        });
        if (!used.equals(values.keySet())) {
            throw new IllegalArgumentException("mail template has no place for a given value");
        }
        if (filled.contains("{{")) {
            throw new IllegalArgumentException("mail template has an unfilled place");
        }
        return filled;
    }

    private static Content content(String data) {
        return Content.builder().data(data).charset("UTF-8").build();
    }

    private static String utf8(String file) {
        return new String(bytes(file), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String file) {
        try (InputStream in = DevAiMailTemplate.class.getResourceAsStream(DIRECTORY + file)) {
            if (in == null) {
                throw new IllegalStateException("mail template file is missing: " + file);
            }
            return in.readAllBytes();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
