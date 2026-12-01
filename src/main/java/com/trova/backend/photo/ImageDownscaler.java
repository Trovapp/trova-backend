package com.trova.backend.photo;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

/**
 * Gemini에 보낼 작은 JPEG(긴 변 384px)로 줄인다 — 입력 토큰과 전송량을 줄인다. 읽을 수 없는 형식(webp 등)이면 빈 값.
 *
 * 외부 이미지라 디코딩 전에 헤더의 가로·세로를 먼저 본다. 픽셀 수가 MAX_PIXELS를 넘으면 건너뛰고(압축 폭탄·초고해상도),
 * 넘지 않아도 subsampling으로 긴 변 MAX_SIDE의 2배 근처까지만 디코딩한다 — 원본 전체를 메모리에 펴지 않는다(-Xmx144m).
 */
final class ImageDownscaler {

    static final int MAX_SIDE = 384;
    static final long MAX_PIXELS = 40_000_000L;

    private ImageDownscaler() {
    }

    static Optional<byte[]> toSmallJpeg(byte[] source) {
        return toSmallJpeg(source, MAX_PIXELS);
    }

    static Optional<byte[]> toSmallJpeg(byte[] source, long maxPixels) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(source))) {
            if (input == null) {
                return Optional.empty();
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                return Optional.empty();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                BufferedImage image = decodeSmall(reader, maxPixels);
                return image == null ? Optional.empty() : encode(image);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static BufferedImage decodeSmall(ImageReader reader, long maxPixels) throws IOException {
        int sourceWidth = reader.getWidth(0);
        int sourceHeight = reader.getHeight(0);
        if (sourceWidth <= 0 || sourceHeight <= 0 || (long) sourceWidth * sourceHeight > maxPixels) {
            return null;
        }
        int step = Math.max(1, Math.max(sourceWidth, sourceHeight) / (MAX_SIDE * 2));
        ImageReadParam param = reader.getDefaultReadParam();
        param.setSourceSubsampling(step, step, 0, 0);
        return reader.read(0, param);
    }

    private static Optional<byte[]> encode(BufferedImage image) throws IOException {
        double scale = Math.min(1.0, (double) MAX_SIDE / Math.max(image.getWidth(), image.getHeight()));
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        BufferedImage small = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = small.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(small, "jpg", out)) {
            return Optional.empty();
        }
        return Optional.of(out.toByteArray());
    }
}
