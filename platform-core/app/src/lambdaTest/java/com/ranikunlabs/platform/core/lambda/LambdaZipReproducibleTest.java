package com.ranikunlabs.platform.core.lambda;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

/**
 * lambdaZip 설정이 빠지면 실패한다(RPL-633): 파일 시각 비보존(모든 항목 같은 시각), 권한 고정(파일 0644,
 * 폴더 0755). 바깥 zip과, 안에 든 프로젝트 jar(*-SNAPSHOT.jar)를 같은 규칙으로 검사한다.
 * 중앙 디렉터리를 직접 읽는다. java.util.zip은 권한을 주지 않는다. 항목 순서는 Gradle이 정한 고정 순서라 이
 * 시험이 아니라 같은 커밋을 두 umask에서 빌드해 SHA-256을 비교하는 검사로 확인한다.
 */
class LambdaZipReproducibleTest {

    private static final int CENTRAL_HEADER = 0x02014b50;
    private static final int END_OF_CENTRAL_DIRECTORY = 0x06054b50;
    private static final int UNIX_FILE_MODE = 0100644;
    private static final int UNIX_DIRECTORY_MODE = 040755;

    @Test
    void entriesShareOneTimeAndHaveFixedUnixModes() throws Exception {
        byte[] zip = Files.readAllBytes(Path.of(System.getProperty("platform.lambda.zip")));
        assertEntriesFixed(zip, "lambda zip");
    }

    /** 바깥 zip의 항목을 검사하고, 그 안의 .jar 항목은 내용을 꺼내 같은 규칙으로 다시 검사한다. */
    private static void assertEntriesFixed(byte[] zip, String where) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int end = endOfCentralDirectory(zip, buffer);
        int count = buffer.getShort(end + 10) & 0xffff;
        int offset = buffer.getInt(end + 16);

        int time = -1;
        int date = -1;
        for (int i = 0; i < count; i++) {
            assertThat(buffer.getInt(offset)).as("%s: central header %d", where, i).isEqualTo(CENTRAL_HEADER);
            int entryTime = buffer.getShort(offset + 12) & 0xffff;
            int entryDate = buffer.getShort(offset + 14) & 0xffff;
            if (time < 0) {
                time = entryTime;
                date = entryDate;
            }
            assertThat(entryTime).as("%s: time of entry %d", where, i).isEqualTo(time);
            assertThat(entryDate).as("%s: date of entry %d", where, i).isEqualTo(date);

            int nameLength = buffer.getShort(offset + 28) & 0xffff;
            int extraLength = buffer.getShort(offset + 30) & 0xffff;
            int commentLength = buffer.getShort(offset + 32) & 0xffff;
            int mode = (int) ((buffer.getInt(offset + 38) & 0xffffffffL) >>> 16);
            String name = new String(zip, offset + 46, nameLength, StandardCharsets.UTF_8);
            boolean directory = name.endsWith("/");
            assertThat(mode).as("%s: unix mode of %s", where, name)
                    .isEqualTo(directory ? UNIX_DIRECTORY_MODE : UNIX_FILE_MODE);

            offset += 46 + nameLength + extraLength + commentLength;
        }

        try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                // 프로젝트가 만든 jar(*-SNAPSHOT.jar)만 안쪽까지 본다. 외부 의존 jar는 upstream 바이트를 그대로 복사하므로
                // 안쪽 시각을 우리가 정할 수 없다. 외부 jar도 바깥 항목의 시각·권한은 위에서 검사한다.
                if (entry.getName().endsWith("-SNAPSHOT.jar")) {
                    assertEntriesFixed(readAll(in), where + " > " + entry.getName());
                }
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        in.transferTo(out);
        return out.toByteArray();
    }

    private static int endOfCentralDirectory(byte[] zip, ByteBuffer buffer) {
        for (int p = zip.length - 22; p >= 0; p--) {
            if (buffer.getInt(p) == END_OF_CENTRAL_DIRECTORY) {
                return p;
            }
        }
        throw new IllegalStateException("zip has no end of central directory");
    }
}
