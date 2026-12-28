package com.trova.backend.photo;

import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PhotoCandidateRulesTest {

    private static KakaoImage image(String imageUrl, int width, int height, String site, String docUrl) {
        return new KakaoImage("blog", imageUrl + "#t", imageUrl, width, height, site, docUrl);
    }

    @Test
    void 작거나_비율이_이상하거나_쇼핑_광고_출처면_뺀다() {
        PhotoCandidateRules.Result result = PhotoCandidateRules.apply(List.of(
                image("https://a.com/ok.jpg", 800, 600, "티스토리", "https://a.com/1"),
                image("https://a.com/small.jpg", 300, 200, "티스토리", "https://a.com/2"),
                image("https://a.com/banner.jpg", 1200, 300, "티스토리", "https://a.com/3"),
                image("https://a.com/x.jpg", 800, 600, "쿠팡", "https://www.coupang.com/vp/1"),
                image("https://a.com/event_coupon.jpg", 800, 600, "티스토리", "https://a.com/4"),
                image("http://a.com/plain.jpg", 800, 600, "티스토리", "https://a.com/5")));

        assertThat(result.kept()).extracting(KakaoImage::imageUrl).containsExactly("https://a.com/ok.jpg");
        assertThat(result.rejected()).extracting(PhotoCandidateRules.Rejected::reason)
                .anySatisfy(r -> assertThat(r).startsWith("작음"))
                .anySatisfy(r -> assertThat(r).startsWith("비율"))
                .anySatisfy(r -> assertThat(r).startsWith("출처"))
                .anySatisfy(r -> assertThat(r).startsWith("광고 단어"))
                .anySatisfy(r -> assertThat(r).isEqualTo("https 아님"));
    }

    @Test
    void 같은_이미지와_같은_글의_세_번째_이미지는_뺀다() {
        PhotoCandidateRules.Result result = PhotoCandidateRules.apply(List.of(
                image("https://a.com/1.jpg", 800, 600, "블로그", "https://blog/1"),
                image("https://a.com/1.jpg?w=2", 800, 600, "블로그", "https://blog/9"),
                image("https://a.com/2.jpg", 800, 600, "블로그", "https://blog/1"),
                image("https://a.com/3.jpg", 800, 600, "블로그", "https://blog/1")));

        assertThat(result.kept()).extracting(KakaoImage::imageUrl).containsExactly("https://a.com/1.jpg", "https://a.com/2.jpg");
    }

    @Test
    void Gemini_답에서_범위_밖_번호와_중복을_버리고_최대_3장() {
        GeminiPhotoPicker.Picks picks = GeminiPhotoPicker.parse(
                "```json\n{\"picks\":[4,9,4,1,0,2],\"reasons\":{\"3\":\"지도\",\"x\":\"무시\"}}\n```", 5).orElseThrow();

        assertThat(picks.picks()).containsExactly(4, 1, 0);
        assertThat(picks.reasons()).containsEntry(3, "지도").hasSize(1);
    }

    @Test
    void Gemini가_번호를_문자열로_답해도_고른_사진으로_읽는다() {
        GeminiPhotoPicker.Picks picks = GeminiPhotoPicker.parse(
                "{\"picks\":[\"2\",\" 0 \",\"x\",\"7\"],\"reasons\":{\"2\":\"정문\"}}", 5).orElseThrow();

        assertThat(picks.picks()).containsExactly(2, 0);
    }

    @Test
    void Gemini_답을_읽을_수_없으면_빈_값() {
        assertThat(GeminiPhotoPicker.parse("사진 0과 1이 좋아요", 3)).isEmpty();
        assertThat(GeminiPhotoPicker.parse("{\"reasons\":{}}", 3)).isEmpty();
    }

    @Test
    void 주소에서_동을_먼저_없으면_구를_검색어_동네로_쓴다() {
        assertThat(KakaoPhotoSelector.areaToken("서울 마포구 연남동 223-14")).isEqualTo("연남동");
        assertThat(KakaoPhotoSelector.areaToken("서울특별시 중구 을지로3가 1")).isEqualTo("을지로3가");
        assertThat(KakaoPhotoSelector.areaToken("서울특별시 마포구 동교로46길 25")).isEqualTo("마포구");
        assertThat(KakaoPhotoSelector.areaToken("제주특별자치도 서귀포시 대정읍 마라리")).isEqualTo("대정읍");
    }
}
