package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 외부 사진 API 사용량(달 단위, T51). 키는 "google-photo:2026-12"처럼 제공자와 달이다.
 * 늘릴 때는 GooglePhotoMonthlyCap의 조건부 UPDATE 한 문장으로만 늘린다(동시 요청에서도 상한을 넘지 않게).
 */
@Entity
@Table(name = "photo_api_usage")
public class PhotoApiUsage {

    @Id
    @Column(name = "usage_key", length = 40)
    private String usageKey;

    @Column(nullable = false)
    private int used;

    protected PhotoApiUsage() {
    }

    public String getUsageKey() { return usageKey; }
    public int getUsed() { return used; }
}
