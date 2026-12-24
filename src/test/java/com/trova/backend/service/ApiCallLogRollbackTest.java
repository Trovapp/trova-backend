package com.trova.backend.service;

import com.trova.backend.admin.AiDashboardService;
import com.trova.backend.embedding.GeminiEmbeddingClient;
import com.trova.backend.entity.Place;
import com.trova.backend.recommendation.PlaceEmbeddingService;
import com.trova.backend.repository.PlaceEmbeddingJdbcRepository;
import com.trova.backend.repository.PlaceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 외부 호출은 나갔는데 바깥 트랜잭션이 롤백되는 경우의 호출 기록(T106). 장소 담기·끼워 넣기·교체가 임베딩을 만든 뒤
 * 여행 삭제와 겹쳐 404로 끝나는 경우를 같은 트랜잭션 안의 임베딩 확인과 404 예외로 흉내 낸다. Gemini는 가짜다.
 */
@SpringBootTest
class ApiCallLogRollbackTest {

    private static final String OPERATION = "place-embedding-batch";

    @Autowired private ApiCallLogService apiCallLogService;
    @Autowired private AiDashboardService aiDashboardService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private final GeminiEmbeddingClient gemini = mock(GeminiEmbeddingClient.class);
    private final PlaceRepository placeRepository = mock(PlaceRepository.class);
    private final PlaceEmbeddingJdbcRepository embeddingRepository = mock(PlaceEmbeddingJdbcRepository.class);
    private PlaceEmbeddingService embeddings;
    private TransactionTemplate tx;
    private long maxIdBefore;

    @BeforeEach
    void setUp() {
        embeddings = new PlaceEmbeddingService(gemini, placeRepository, embeddingRepository, apiCallLogService);
        tx = new TransactionTemplate(transactionManager);
        when(placeRepository.findIdsWithEmbedding(anyList())).thenReturn(List.of());
        when(gemini.embedBatch(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return Optional.of(texts.stream().map(text -> new float[]{0.1f, 0.2f}).toList());
        });
        Long max = jdbc.queryForObject("select max(id) from api_call_logs", Long.class);
        maxIdBefore = max == null ? 0 : max;
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from api_call_logs where id > ?", maxIdBefore);
    }

    @Test
    void 임베딩을_만든_뒤_404로_롤백돼도_호출_기록이_남아_오늘_Gemini_사용량에_잡힌다() {
        LocalDateTime dayStart = AiDashboardService.geminiDayStart();
        long usageBefore = aiDashboardService.geminiCallsSince(dayStart);

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            embeddings.ensureEmbeddings(places(2));
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        })).isInstanceOf(ResponseStatusException.class);

        verify(gemini).embedBatch(anyList());
        // 묶음 호출 한 번이지만 무료 한도는 문장 수로 세므로 두 줄이다.
        assertThat(newRows()).isEqualTo(2);
        // 관리자 요약의 오늘 Gemini 사용량 카드(한도 경고)가 읽는 집계다. 롤백된 호출도 센다.
        assertThat(aiDashboardService.geminiCallsSince(dayStart) - usageBefore).isEqualTo(2);
    }

    @Test
    void 커밋되면_기록을_한_번만_남긴다() {
        tx.executeWithoutResult(status -> embeddings.ensureEmbeddings(places(3)));

        assertThat(newRows()).isEqualTo(3);
    }

    @Test
    void 트랜잭션_밖의_호출은_바로_한_번만_남긴다() {
        embeddings.ensureEmbeddings(places(1));

        assertThat(newRows()).isEqualTo(1);
    }

    @Test
    void 바깥_트랜잭션이_롤백돼도_실패한_호출의_기록이_남는다() {
        when(gemini.embedBatch(anyList())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            embeddings.ensureEmbeddings(places(2));
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        })).isInstanceOf(ResponseStatusException.class);

        assertThat(jdbc.queryForObject(
                "select count(*) from api_call_logs where id > ? and operation = ? and success = false",
                Integer.class, maxIdBefore, OPERATION)).isEqualTo(2);
    }

    private int newRows() {
        return jdbc.queryForObject("select count(*) from api_call_logs where id > ? and operation = ?",
                Integer.class, maxIdBefore, OPERATION);
    }

    private static List<Place> places(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> {
            Place place = new Place("t106-" + i, "장소 " + i, "cafe", 4.5, 10, null, 35.1, 129.0, "부산");
            ReflectionTestUtils.setField(place, "id", 9_000_000L + i);
            return place;
        }).toList();
    }
}
