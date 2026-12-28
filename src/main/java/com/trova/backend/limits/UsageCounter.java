package com.trova.backend.limits;

import com.trova.backend.repository.PhotoApiUsageRepository;
import org.springframework.stereotype.Service;

/**
 * 서버 전체·사용자별 외부 호출 횟수를 DB 한 줄(photo_api_usage)에 센다(ADR 0079). 사진 한도(T51)와 같은 표·같은 방식이다.
 * 늘리기는 조건부 UPDATE 한 문장이라 동시 요청에서도 상한을 넘지 않고, 서버를 다시 띄워도 값이 남는다.
 * 키는 "종류:날짜" 또는 "종류:날짜:사용자"이고 usage_key는 varchar(40)이다.
 * 문장마다 바깥 트랜잭션과 따로 커밋한다(PhotoApiUsageRepository). 그래서 잠금은 짧고, 바깥이 롤백돼도 잡은 몫은 남는다.
 * 돌려줄 일이 있으면 부른 쪽이 release로 직접 돌려준다.
 */
@Service
public class UsageCounter {

    static final int MAX_KEY_LENGTH = 40;

    private final PhotoApiUsageRepository repository;

    public UsageCounter(PhotoApiUsageRepository repository) {
        this.repository = repository;
    }

    /** count만큼 잡는다. 잡으면 상한을 넘게 되면 하나도 잡지 않고 false. */
    public boolean tryReserve(String key, int count, int cap) {
        if (count <= 0) {
            return true;
        }
        requireKey(key);
        if (repository.reserve(key, count, cap) == 1) {
            return true;
        }
        // 그날(그달) 첫 요청이면 줄이 없어서 0이다. 줄을 만들고 한 번만 다시 시도한다.
        repository.insertIfAbsent(key);
        return repository.reserve(key, count, cap) == 1;
    }

    /** 상한 없이 더한다. 이미 일어난 호출을 뒤늦게 셀 때만 쓴다. */
    public void add(String key, int count) {
        if (count <= 0) {
            return;
        }
        requireKey(key);
        if (repository.add(key, count) == 0) {
            repository.insertIfAbsent(key);
            repository.add(key, count);
        }
    }

    /** 적어도 value가 되게 올린다. */
    public void raiseTo(String key, int value) {
        requireKey(key);
        if (repository.raiseTo(key, value) == 0) {
            repository.insertIfAbsent(key);
            repository.raiseTo(key, value);
        }
    }

    /** 잡아 둔 몫을 돌려준다. */
    public void release(String key, int count) {
        if (count > 0) {
            repository.release(key, count);
        }
    }

    /** prefix로 시작하고 글자 순서로 before보다 앞선 줄을 지운다. 지난 날짜의 사용자별 줄을 정리할 때 쓴다. */
    public int deleteBefore(String prefix, String before) {
        return repository.deleteByPrefixBefore(prefix + "%", before);
    }

    public int used(String key) {
        return repository.findUsed(key).orElse(0);
    }

    private static void requireKey(String key) {
        if (key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("사용량 키가 너무 깁니다: " + key);
        }
    }
}
