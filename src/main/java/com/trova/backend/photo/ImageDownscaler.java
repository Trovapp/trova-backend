package com.trova.backend.photo;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.MultiPixelPackedSampleModel;
import java.awt.image.SampleModel;
import java.awt.image.SinglePixelPackedSampleModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

/**
 * Gemini에 보낼 작은 JPEG(긴 변 384px)로 줄인다 — 입력 토큰과 전송량을 줄인다. 읽을 수 없는 형식(webp 등)이면 빈 값.
 *
 * 외부 이미지라 디코딩 전에 헤더의 가로·세로를 먼저 본다. 픽셀 수가 MAX_PIXELS를 넘거나 한 변이 MAX_SIDE_PX를 넘으면
 * 건너뛰고(압축 폭탄·초고해상도·아주 긴 이미지),
 * 넘지 않아도 subsampling으로 줄여 읽어 원본 전체를 메모리에 펴지 않는다(-Xmx144m).
 *
 * 줄여 읽는 정도는 디코딩 결과 배열이 MAX_DECODED_BYTES(480KiB)를 넘지 않게 정한다(#593). 운영 힙 144MiB에서 G1 영역은 1MiB라
 * 512KiB를 넘는 배열 하나는 Humongous 할당이 되고, 사진 요청이 몰리면 이것이 힙을 채워 Full GC 16~27초를 만들었다
 * (memory-diet 1단계). 예전에는 긴 변 768px 미만이면 원본 그대로 폈다(1200×900이면 3.1MiB 한 배열, 한 장에 힙 할당 9.2MB).
 */
final class ImageDownscaler {

    static final int MAX_SIDE = 384;
    static final long MAX_PIXELS = 40_000_000L;
    /**
     * 한 변의 상한. 픽셀 수만 보면 40,000,000×1 같은 아주 긴 PNG가 통과하는데, PNG 리더는 subsampling을 해도 줄 하나를
     * 원본 폭으로 읽어(줄 버퍼 여러 개) 힙 144MiB를 넘길 수 있다(OutOfMemoryError는 아래 catch에 잡히지 않음). 사진 후보는
     * 이보다 훨씬 작다. 16384px RGBA 한 줄은 64KiB다.
     */
    static final int MAX_SIDE_PX = 16_384;
    /** 디코딩해 한 번에 펴는 픽셀 배열의 상한. G1 Humongous 기준(영역 1MiB의 절반 = 512KiB)보다 작게. */
    static final long MAX_DECODED_BYTES = 480L * 1024;
    private static final int WORST_BYTES_PER_PIXEL = 4;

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

    /**
     * 디코딩 결과의 긴 변이 MAX_SIDE 이상이 되는 가장 큰 간격에서 시작해(화질), 결과 배열이 MAX_DECODED_BYTES를 넘으면 간격을 늘린다.
     * 예: 1200×900 RGB → 간격 3, 400×300 = 352KiB. 700×700 RGB → 간격 2, 350×350 = 359KiB.
     */
    static int subsamplingStep(int width, int height, int bytesPerPixel) {
        int step = Math.max(1, Math.max(width, height) / MAX_SIDE);
        while (decodedBytes(width, height, step, bytesPerPixel) > MAX_DECODED_BYTES) {
            step++;
        }
        return step;
    }

    static long decodedBytes(int width, int height, int step, int bytesPerPixel) {
        return (long) Math.ceilDiv(width, step) * Math.ceilDiv(height, step) * bytesPerPixel;
    }

    private static BufferedImage decodeSmall(ImageReader reader, long maxPixels) throws IOException {
        int sourceWidth = reader.getWidth(0);
        int sourceHeight = reader.getHeight(0);
        if (sourceWidth <= 0 || sourceHeight <= 0 || sourceWidth > MAX_SIDE_PX || sourceHeight > MAX_SIDE_PX
                || (long) sourceWidth * sourceHeight > maxPixels) {
            return null;
        }
        int step = subsamplingStep(sourceWidth, sourceHeight, bytesPerPixel(reader));
        ImageReadParam param = reader.getDefaultReadParam();
        param.setSourceSubsampling(step, step, 0, 0);
        return reader.read(0, param);
    }

    /** 리더가 만들 이미지의 픽셀당 바이트(예: JPEG·RGB PNG 3, RGBA 4, 회색 1). 모르면 가장 큰 4로 본다. */
    private static int bytesPerPixel(ImageReader reader) {
        try {
            Iterator<ImageTypeSpecifier> types = reader.getImageTypes(0);
            if (!types.hasNext()) {
                return WORST_BYTES_PER_PIXEL;
            }
            SampleModel model = types.next().getSampleModel(1, 1);
            int elementBytes = Math.max(1, DataBuffer.getDataTypeSize(model.getDataType()) / 8);
            if (model instanceof SinglePixelPackedSampleModel || model instanceof MultiPixelPackedSampleModel) {
                return elementBytes;
            }
            return Math.max(1, model.getNumBands() * elementBytes);
        } catch (IOException | RuntimeException e) {
            return WORST_BYTES_PER_PIXEL;
        }
    }

    private static Optional<byte[]> encode(BufferedImage image) throws IOException {
        double scale = Math.min(1.0, (double) MAX_SIDE / Math.max(image.getWidth(), image.getHeight()));
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        // 3바이트 BGR: 384×384여도 432KiB라 Humongous가 되지 않는다(INT_RGB면 576KiB).
        BufferedImage small = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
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
