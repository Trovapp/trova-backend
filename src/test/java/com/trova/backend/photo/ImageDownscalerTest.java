package com.trova.backend.photo;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
