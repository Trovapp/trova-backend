package com.trova.backend.photo;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;

class ImageDownscalerTest {

    @Test
    void 헤더의_크기가_픽셀_상한을_넘으면_디코딩하지_않고_빈_값() throws IOException {
        // 7000×7000 = 4,900만 픽셀 — 실제 데이터는 거의 없어도 헤더만으로 거른다.
        assertThat(ImageDownscaler.toSmallJpeg(pngHeaderOnly(7000, 7000))).isEmpty();
        assertThat(ImageDownscaler.toSmallJpeg(pngHeaderOnly(100_000, 100_000))).isEmpty();
    }

    @Test
    void 픽셀_수는_상한_안이어도_한_변이_너무_길면_디코딩하지_않고_빈_값() throws IOException {
        // 40,000,000×1은 픽셀 수(4천만)는 상한과 같지만, PNG 리더가 원본 폭으로 줄 버퍼를 잡아 힙을 넘길 수 있다.
        assertThat(ImageDownscaler.toSmallJpeg(pngHeaderOnly(40_000_000, 1))).isEmpty();
        assertThat(ImageDownscaler.toSmallJpeg(png(new BufferedImage(50_000, 1, BufferedImage.TYPE_BYTE_GRAY)))).isEmpty();
        assertThat(ImageDownscaler.toSmallJpeg(png(new BufferedImage(1, 50_000, BufferedImage.TYPE_BYTE_GRAY)))).isEmpty();
        // 상한과 같은 변은 줄인다.
        assertThat(ImageDownscaler.toSmallJpeg(png(new BufferedImage(ImageDownscaler.MAX_SIDE_PX, 4,
                BufferedImage.TYPE_BYTE_GRAY)))).isPresent();
    }

    @Test
    void 픽셀_수가_상한과_같으면_줄이고_하나라도_넘으면_건너뛴다() throws IOException {
        byte[] image = png(new BufferedImage(1000, 1000, BufferedImage.TYPE_INT_RGB));

        assertThat(ImageDownscaler.toSmallJpeg(image, 1_000_000)).isPresent();
        assertThat(ImageDownscaler.toSmallJpeg(image, 999_999)).isEmpty();
    }

    @Test
    void 픽셀_상한_안의_큰_이미지는_긴_변_384px_JPEG로_줄인다() throws IOException {
        byte[] large = png(new BufferedImage(6000, 4000, BufferedImage.TYPE_BYTE_GRAY));

        Optional<byte[]> small = ImageDownscaler.toSmallJpeg(large);

        assertThat(small).isPresent();
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(small.get()));
        assertThat(decoded.getWidth()).isEqualTo(384);
        assertThat(decoded.getHeight()).isEqualTo(256);
    }

    @Test
    void 작은_이미지는_그대로_크기를_유지한다() throws IOException {
        Optional<byte[]> small = ImageDownscaler.toSmallJpeg(png(new BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB)));

        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(small.orElseThrow()));
        assertThat(decoded.getWidth()).isEqualTo(300);
        assertThat(decoded.getHeight()).isEqualTo(200);
    }

    @Test
    void 사진_후보_크기에서_한_번에_펴는_픽셀_배열은_G1_Humongous_기준보다_작다() {
        // 운영 -Xmx144m이면 G1 영역이 1MiB라 512KiB를 넘는 배열 하나가 Humongous가 된다(#593, 1단계 GC 로그 186줄).
        int[][] sizes = {{1200, 900}, {4000, 3000}, {1920, 1080}, {767, 767}, {700, 700}, {400, 300}, {384, 384}, {900, 1600}};
        for (int[] size : sizes) {
            for (int bytesPerPixel : new int[]{1, 3, 4}) {
                int step = ImageDownscaler.subsamplingStep(size[0], size[1], bytesPerPixel);
                assertThat(ImageDownscaler.decodedBytes(size[0], size[1], step, bytesPerPixel))
                        .as("%dx%d, %d바이트/픽셀, step %d", size[0], size[1], bytesPerPixel, step)
                        .isLessThanOrEqualTo(ImageDownscaler.MAX_DECODED_BYTES);
                // 화질: 디코딩 결과의 긴 변이 최종 크기(384)의 절반보다 작아지지 않는다.
                int decodedLong = Math.ceilDiv(Math.max(size[0], size[1]), step);
                assertThat(decodedLong).as("%dx%d 긴 변", size[0], size[1])
                        .isGreaterThanOrEqualTo(Math.min(Math.max(size[0], size[1]), ImageDownscaler.MAX_SIDE / 2));
            }
        }
    }

    @Test
    void 가로_1200_세로_900_사진_한_장을_줄일_때_힙_할당은_5MiB_아래다() throws IOException {
        // 가짜 외부 API·1단계 측정과 같은 크기. 고치기 전에는 원본 그대로(1200×900×3 = 3.1MiB) 한 배열로 폈고,
        // 이 테스트 기준 한 장에 9,186,808바이트를 할당했다(고친 뒤 1,912,672바이트, 맥 arm64 Temurin 21, #593).
        // 할당량은 JDK·OS의 ImageIO 내부 버퍼에 따라 달라진다. 기준은 고친 뒤 값의 2배 넘게 여유를 두되, 예전 방식으로
        // 되돌린 변이(8,074,992바이트)는 여전히 잡는 5MiB로 둔다. 화질·배열 크기는 subsamplingStep·decodedBytes 테스트가 본다.
        byte[] source = png(pattern(1200, 900));
        ImageDownscaler.toSmallJpeg(source); // ImageIO 첫 로딩 몫은 빼고 잰다

        long before = allocatedBytes();
        Optional<byte[]> small = ImageDownscaler.toSmallJpeg(source);
        long used = allocatedBytes() - before;

        System.out.printf("[ImageDownscaler] 1200x900 PNG(%d바이트) 줄이기 힙 할당 %,d바이트%n", source.length, used);
        assertThat(small).isPresent();
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(small.get()));
        assertThat(decoded.getWidth()).isEqualTo(384);
        assertThat(decoded.getHeight()).isEqualTo(288);
        assertThat(used).isLessThan(5L * 1024 * 1024);
    }

    private static BufferedImage pattern(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, (x * 31 + y * 17) & 0xFFFFFF);
            }
        }
        return image;
    }

    private static long allocatedBytes() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getCurrentThreadAllocatedBytes();
    }

    @Test
    void 이미지가_아니면_빈_값() {
        assertThat(ImageDownscaler.toSmallJpeg("not an image".getBytes(StandardCharsets.UTF_8))).isEmpty();
    }

    private static byte[] png(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    /** 서명 + IHDR(가로·세로) + 빈 IDAT + IEND — 디코딩하면 거대한 버퍼를 잡을 크기를 헤더로만 주장하는 PNG. */
    private static byte[] pngHeaderOnly(int width, int height) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        ByteBuffer ihdr = ByteBuffer.allocate(13);
        ihdr.putInt(width).putInt(height).put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        chunk(out, "IHDR", ihdr.array());
        chunk(out, "IDAT", new byte[]{0x78, (byte) 0x9C, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01});
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        out.write(ByteBuffer.allocate(4).putInt(data.length).array());
        out.write(typeBytes);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
}
