package com.trova.backend.controller;

import com.trova.backend.controller.BookingLinksController.Provider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.net.URI;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class BookingLinksControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void 로그인_없이_읽고_하루_캐시하며_제휴_번호가_없으면_null이다() throws Exception {
        mockMvc.perform(get("/api/booking-links"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "max-age=86400, public"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.providers[0].id").value("naver-hotels"))
                .andExpect(jsonPath("$.providers[0].kinds[0]").value("LODGING"))
                .andExpect(jsonPath("$.providers[0].regions[0]").value("DOMESTIC"))
                .andExpect(jsonPath("$.providers[0].template").value(
                        "https://hotels.naver.com/accommodation/search/{q}/domestic?checkIn={in}&checkOut={out}&adultCnt={n}"))
                .andExpect(jsonPath("$.providers.length()").value(6))
                .andExpect(jsonPath("$.providers[1].id").value("booking"))
                .andExpect(jsonPath("$.providers[1].affiliateParam").value("aid"))
                .andExpect(jsonPath("$.providers[1].affiliateId").value(org.hamcrest.Matchers.nullValue()));
    }

    private static List<String> ids(List<Provider> providers, String kind, String region) {
        return providers.stream()
                .filter(p -> p.kinds().contains(kind) && p.regions().contains(region))
                .map(Provider::id)
                .toList();
    }

    @Test
    void 종류와_국내외로_거르면_확정한_업체가_고정_순서로_나온다() {
        List<Provider> providers = new BookingLinksController("", "").bookingLinks().getBody().providers();

        // 첫 업체가 대표 버튼, 나머지가 "다른 곳에서 찾기"(정책 P3·P4). 아고다는 지역 검색 주소를 확인하지 못해 뺐다.
        assertThat(ids(providers, "LODGING", "DOMESTIC")).containsExactly("naver-hotels", "booking");
        assertThat(ids(providers, "LODGING", "OVERSEAS")).containsExactly("booking");
        assertThat(providers).extracting(Provider::id).doesNotContain("agoda");
        assertThat(ids(providers, "TOUR", "DOMESTIC")).containsExactly("myrealtrip");
        assertThat(ids(providers, "TOUR", "OVERSEAS")).containsExactly("klook");
        assertThat(ids(providers, "RESTAURANT", "DOMESTIC")).containsExactly("naver-map");
        assertThat(ids(providers, "RESTAURANT", "OVERSEAS")).containsExactly("google-maps");
    }

    @Test
    void 환경_변수의_제휴_번호를_내려_주고_빈_값은_null로_둔다() {
        List<Provider> providers = new BookingLinksController(" 1234 ", "kl-9").bookingLinks().getBody().providers();

        assertThat(providers).filteredOn(p -> p.id().equals("booking")).singleElement()
                .satisfies(p -> assertThat(p.affiliateId()).isEqualTo("1234"));
        assertThat(providers).filteredOn(p -> p.id().equals("klook")).singleElement()
                .satisfies(p -> assertThat(p.affiliateId()).isEqualTo("kl-9"));

        List<Provider> blank = new BookingLinksController("  ", "").bookingLinks().getBody().providers();
        assertThat(blank).filteredOn(p -> p.id().equals("booking")).singleElement()
                .satisfies(p -> assertThat(p.affiliateId()).isNull());
        assertThat(blank).filteredOn(p -> p.id().equals("klook")).singleElement()
                .satisfies(p -> assertThat(p.affiliateId()).isNull());
    }

    // 앱이 열어도 되는 업체 주소. 틀을 바꿀 때 엉뚱한 곳(오타 도메인, 서버 경유 주소)으로 가지 않게 막는다.
    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "hotels.naver.com", "www.booking.com", "www.myrealtrip.com", "www.klook.com",
            "m.map.naver.com", "www.google.com");

    @Test
    void 모든_틀의_호스트는_허용한_업체_도메인_안이다() {
        List<Provider> providers = new BookingLinksController("1", "2").bookingLinks().getBody().providers();

        assertThat(providers).allSatisfy(p -> {
            String filled = p.template().replace("{q}", "jeju").replace("{in}", "2027-01-10")
                    .replace("{out}", "2027-01-11").replace("{n}", "2");
            assertThat(URI.create(filled).getHost()).as(p.id()).isIn(ALLOWED_HOSTS);
        });
        assertThat(providers).filteredOn(p -> p.id().equals("naver-map")).singleElement()
                .satisfies(p -> assertThat(p.template())
                        .isEqualTo("https://m.map.naver.com/search2/search.naver?query={q}"));
    }

    @Test
    void 모든_틀은_https이고_제휴_칸이_없는_업체는_제휴_번호도_없다() {
        List<Provider> providers = new BookingLinksController("1", "2").bookingLinks().getBody().providers();

        assertThat(providers).allSatisfy(p -> {
            assertThat(p.template()).startsWith("https://").contains("{q}");
            if (p.affiliateParam() == null) {
                assertThat(p.affiliateId()).isNull();
            }
        });
    }
}
