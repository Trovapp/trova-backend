# 결과 요약 (analyze_heap.py report)

## M1 단계마다 설명한 몫

| 회차 | 시점 | 살아 있는 힙 MiB(덤프) | 히스토그램 MiB | 이름 있는 묶음 MiB | 나머지 상위 종류 20개 MiB | 설명한 몫 | 판정 |
|---|---|---|---|---|---|---|---|
| r1 | idle | 66.4 | 66.4 | 40.0 | 18.4 | 88.0% | 통과 |
| r1 | u50 | 94.3 | 94.0 | 59.8 | 23.4 | 88.3% | 통과 |
| r1 | u100 | 111.2 | 107.1 | 75.4 | 24.2 | 89.6% | 통과 |
| r1 | u150 | 117.9 | 113.0 | 83.2 | 23.5 | 90.5% | 통과 |
| r2 | idle | 66.9 | 66.4 | 40.4 | 18.6 | 88.2% | 통과 |
| r2 | u50 | 89.4 | 94.8 | 55.9 | 22.9 | 88.1% | 통과 |
| r2 | u100 | 114.5 | 108.2 | 80.4 | 23.5 | 90.7% | 통과 |
| r3-s1 | idle | 66.4 | 66.4 | 40.0 | 18.4 | 88.0% | 통과 |
| r3-s1 | stop30 | 94.9 | 94.6 | 61.0 | 23.3 | 88.8% | 통과 |
| r3-s1 | stop180 | 96.0 | 98.7 | 62.3 | 23.2 | 89.0% | 통과 |
| r4-ps | idle | 66.3 | 66.3 | 40.0 | 18.3 | 88.1% | 통과 |
| r4-ps | u50 | 93.8 | 93.3 | 59.7 | 23.1 | 88.2% | 통과 |
| r4-ps | u100 | 103.5 | 101.2 | 69.1 | 23.6 | 89.5% | 통과 |
| r4-ps | u150 | 112.9 | 112.3 | 78.7 | 23.5 | 90.5% | 통과 |
| r4-ps | stop30 | 98.6 | 98.7 | 64.5 | 23.4 | 89.1% | 통과 |
| r4-ps | stop180 | 93.5 | 93.5 | 59.7 | 23.3 | 88.7% | 통과 |

## 묶음별 크기 MiB (회차마다)

### r1

| 묶음 | idle | u50 | u100 | u150 | 150명 - 부하 없음 |
|---|---|---|---|---|---|
| Tomcat 요청 처리기 | 0.16 | 8.75 | 20.45 | 22.88 | +22.72 |
| 그 밖 작은 묶음(각 64KiB 밑) | 16.28 | 20.41 | 20.16 | 20.26 | +3.97 |
| 스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) | 0.00 | 0.00 | 4.64 | 10.00 | +10.00 |
| 클래스 객체 필드와 문자열 표(덤프에 간선 없음) | 8.70 | 9.08 | 4.58 | 4.53 | -4.17 |
| Spring 빈 공장(이름 있는 빈 밖) | 7.46 | 5.61 | 5.60 | 5.61 | -1.85 |
| 스레드 http-nio-#-exec-# 지역 변수(실행 중) | 0.00 | 3.60 | 2.23 | 3.94 | +3.94 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA | 3.79 | 3.79 | 3.79 | 3.79 | +0.00 |
| 정적 org.hibernate.grammars.hql.HqlParser._decisionToDFA | 3.29 | 3.69 | 3.69 | 3.69 | +0.40 |
| Tomcat 연결(NioSocketWrapper) | 0.00 | 2.31 | 3.55 | 2.87 | +2.87 |
| 이름 없음: java.lang.String | 2.29 | 2.63 | 2.68 | 2.55 | +0.26 |
| 스레드 http-nio-#-exec-# | 0.00 | 1.19 | 2.19 | 2.46 | +2.46 |
| 클래스 로더 org.springframework.boot.loader.launch.LaunchedClassLoader | 1.77 | 1.86 | 1.86 | 1.86 | +0.09 |
| Hibernate 쿼리 해석 캐시 | 0.43 | 1.63 | 1.82 | 1.80 | +1.37 |
| Postgres 연결(PgConnection) | 0.50 | 0.26 | 1.39 | 0.26 | -0.23 |
| 빈 org.springframework.context.annotation.ConfigurationClassPostProcessor.importRegistry | 1.29 | 1.29 | 1.29 | 1.29 | +0.00 |
| 정적 java.lang.invoke.MethodType.internTable | 0.85 | 1.14 | 1.22 | 1.23 | +0.38 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$PlatformClassLoader | 1.00 | 1.10 | 1.10 | 1.10 | +0.10 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$AppClassLoader | 1.00 | 1.07 | 1.07 | 1.07 | +0.07 |
| 클래스 org.springframework.data.jpa.repository.query.HqlParser | 1.07 | 1.07 | 1.07 | 1.07 | +0.00 |
| Hibernate 엔티티 영속기 | 1.03 | 0.95 | 0.98 | 0.99 | -0.04 |
| 빈 jacksonJsonMapper | 0.00 | 0.90 | 1.02 | 1.02 | +1.02 |
| 정적 com.google.genai.JsonSerializable.objectMapper | 0.00 | 0.99 | 0.99 | 0.99 | +0.99 |
| 클래스 org.hibernate.grammars.hql.HqlParser | 0.92 | 0.96 | 0.96 | 0.96 | +0.04 |
| 스레드 org.springframework.kafka.KafkaListenerEndpointContainer##-#-C-# 지역 변수(실행 중) | 0.37 | 0.69 | 0.85 | 0.45 | +0.08 |
| Hibernate 메타모델(MetadataImpl) | 0.84 | 0.84 | 0.84 | 0.84 | -0.00 |
| 정적 org.springframework.boot.loader.zip.ZipContent.cache | 0.81 | 0.81 | 0.81 | 0.81 | +0.00 |
| 이름 없음: org.springframework.data.jpa.mapping.JpaMetamodelMappingContext | 0.00 | 0.75 | 0.75 | 0.75 | +0.75 |
| 정적 sun.security.provider.X509Factory.certCache | 0.67 | 0.52 | 0.52 | 0.52 | -0.15 |
| 빈 prometheusMeterRegistry | 0.45 | 0.64 | 0.66 | 0.66 | +0.21 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._sharedContextCache | 0.65 | 0.65 | 0.65 | 0.65 | +0.00 |
| Micrometer 레지스트리 | 0.46 | 0.62 | 0.58 | 0.46 | -0.00 |
| 이름 없음: org.postgresql.jdbc.PgResultSet | 0.00 | 0.00 | 0.61 | 0.00 | +0.00 |
| 빈 requestMappingHandlerMapping | 0.60 | 0.40 | 0.40 | 0.40 | -0.20 |
| 정적 org.hibernate.grammars.hql.HqlParser._sharedContextCache | 0.56 | 0.59 | 0.59 | 0.59 | +0.03 |
| 스레드 http-nio-#-exec-# 지역 변수(입장 대기) | 0.00 | 0.13 | 0.56 | 0.52 | +0.52 |
| 공유: Micrometer 레지스트리 + 빈 prometheusMeterRegistry | 0.22 | 0.47 | 0.51 | 0.50 | +0.28 |
| 이름 없음: org.apache.kafka.common.telemetry.internals.ClientTelemetryReporter | 0.40 | 0.47 | 0.47 | 0.47 | +0.07 |
| 정적 java.util.ResourceBundle.cacheList | 0.38 | 0.40 | 0.40 | 0.40 | +0.02 |
| 이름 없음: java.lang.invoke.LambdaForm | 0.16 | 0.37 | 0.39 | 0.40 | +0.24 |
| 이름 없음: java.lang.VirtualThread | 0.00 | 0.23 | 0.39 | 0.34 | +0.34 |

### r2

| 묶음 | idle | u50 | u100 | 150명 - 부하 없음 |
|---|---|---|---|---|
| Tomcat 요청 처리기 | 0.17 | 8.77 | 21.79 | +0.00 |
| 그 밖 작은 묶음(각 64KiB 밑) | 16.24 | 20.04 | 20.20 | +0.00 |
| 클래스 객체 필드와 문자열 표(덤프에 간선 없음) | 8.70 | 4.61 | 4.62 | +0.00 |
| Spring 빈 공장(이름 있는 빈 밖) | 7.49 | 5.61 | 5.61 | +0.00 |
| 스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) | 0.81 | 0.00 | 6.96 | +0.00 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA | 3.79 | 3.79 | 3.79 | +0.00 |
| Tomcat 연결(NioSocketWrapper) | 0.00 | 2.15 | 3.71 | +0.00 |
| 정적 org.hibernate.grammars.hql.HqlParser._decisionToDFA | 3.29 | 3.69 | 3.69 | +0.00 |
| 스레드 http-nio-#-exec-# 지역 변수(실행 중) | 0.00 | 3.59 | 3.59 | +0.00 |
| 이름 없음: java.lang.String | 2.29 | 2.53 | 2.55 | +0.00 |
| 스레드 http-nio-#-exec-# | 0.00 | 1.22 | 2.42 | +0.00 |
| 클래스 로더 org.springframework.boot.loader.launch.LaunchedClassLoader | 1.77 | 1.86 | 1.86 | +0.00 |
| Hibernate 쿼리 해석 캐시 | 0.43 | 1.66 | 1.75 | +0.00 |
| 빈 org.springframework.context.annotation.ConfigurationClassPostProcessor.importRegistry | 1.29 | 1.29 | 1.29 | +0.00 |
| 정적 java.lang.invoke.MethodType.internTable | 0.86 | 1.14 | 1.22 | +0.00 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$PlatformClassLoader | 1.00 | 1.10 | 1.10 | +0.00 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$AppClassLoader | 1.00 | 1.07 | 1.07 | +0.00 |
| 클래스 org.springframework.data.jpa.repository.query.HqlParser | 1.07 | 1.07 | 1.07 | +0.00 |
| Hibernate 엔티티 영속기 | 1.03 | 0.97 | 0.99 | +0.00 |
| 빈 jacksonJsonMapper | 0.00 | 0.94 | 1.02 | +0.00 |
| 정적 com.google.genai.JsonSerializable.objectMapper | 0.00 | 0.99 | 0.99 | +0.00 |
| 클래스 org.hibernate.grammars.hql.HqlParser | 0.92 | 0.96 | 0.96 | +0.00 |
| Hibernate 메타모델(MetadataImpl) | 0.84 | 0.84 | 0.84 | +0.00 |
| 정적 org.springframework.boot.loader.zip.ZipContent.cache | 0.81 | 0.81 | 0.81 | +0.00 |
| 이름 없음: org.springframework.data.jpa.mapping.JpaMetamodelMappingContext | 0.00 | 0.76 | 0.76 | +0.00 |
| 정적 sun.security.provider.X509Factory.certCache | 0.67 | 0.52 | 0.52 | +0.00 |
| 빈 prometheusMeterRegistry | 0.44 | 0.64 | 0.66 | +0.00 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._sharedContextCache | 0.65 | 0.65 | 0.65 | +0.00 |
| 스레드 scheduling-# 지역 변수(실행 중) | 0.00 | 0.00 | 0.63 | +0.00 |
| Micrometer 레지스트리 | 0.33 | 0.63 | 0.46 | +0.00 |
| 빈 requestMappingHandlerMapping | 0.60 | 0.41 | 0.40 | +0.00 |
| 정적 org.hibernate.grammars.hql.HqlParser._sharedContextCache | 0.56 | 0.59 | 0.59 | +0.00 |
| 스레드 http-nio-#-exec-# 지역 변수(입장 대기) | 0.00 | 0.12 | 0.56 | +0.00 |
| 스레드 org.springframework.kafka.KafkaListenerEndpointContainer##-#-C-# 지역 변수(실행 중) | 0.37 | 0.39 | 0.51 | +0.00 |
| Postgres 연결(PgConnection) | 0.50 | 0.26 | 0.26 | +0.00 |
| 공유: Micrometer 레지스트리 + 빈 prometheusMeterRegistry | 0.20 | 0.46 | 0.48 | +0.00 |
| Hibernate 영속성 컨텍스트 | 0.00 | 0.47 | 0.00 | +0.00 |
| 이름 없음: org.apache.kafka.common.telemetry.internals.ClientTelemetryReporter | 0.40 | 0.47 | 0.47 | +0.00 |
| 정적 java.util.ResourceBundle.cacheList | 0.38 | 0.40 | 0.40 | +0.00 |
| 이름 없음: java.lang.invoke.LambdaForm | 0.16 | 0.38 | 0.39 | +0.00 |

### r3-s1

| 묶음 | idle | stop30 | stop180 | 150명 - 부하 없음 |
|---|---|---|---|---|
| 그 밖 작은 묶음(각 64KiB 밑) | 16.29 | 20.21 | 19.95 | +0.00 |
| Tomcat 요청 처리기 | 0.16 | 16.37 | 16.37 | +0.00 |
| 클래스 객체 필드와 문자열 표(덤프에 간선 없음) | 8.70 | 4.45 | 6.77 | +0.00 |
| Spring 빈 공장(이름 있는 빈 밖) | 7.46 | 5.61 | 5.62 | +0.00 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA | 3.79 | 3.79 | 3.79 | +0.00 |
| 정적 org.hibernate.grammars.hql.HqlParser._decisionToDFA | 3.29 | 3.69 | 3.69 | +0.00 |
| Postgres 연결(PgConnection) | 0.50 | 2.99 | 2.97 | +0.00 |
| 이름 없음: java.lang.String | 2.29 | 2.54 | 2.53 | +0.00 |
| Hibernate 쿼리 해석 캐시 | 0.43 | 1.86 | 1.87 | +0.00 |
| 클래스 로더 org.springframework.boot.loader.launch.LaunchedClassLoader | 1.77 | 1.86 | 1.86 | +0.00 |
| 스레드 http-nio-#-exec-# | 0.00 | 1.33 | 0.44 | +0.00 |
| 빈 org.springframework.context.annotation.ConfigurationClassPostProcessor.importRegistry | 1.29 | 1.29 | 1.29 | +0.00 |
| 정적 java.lang.invoke.MethodType.internTable | 0.86 | 1.22 | 1.22 | +0.00 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$PlatformClassLoader | 1.00 | 1.10 | 1.10 | +0.00 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$AppClassLoader | 1.00 | 1.07 | 1.07 | +0.00 |
| 클래스 org.springframework.data.jpa.repository.query.HqlParser | 1.07 | 1.07 | 1.07 | +0.00 |
| Hibernate 엔티티 영속기 | 1.03 | 0.97 | 1.00 | +0.00 |
| 빈 jacksonJsonMapper | 0.00 | 1.01 | 1.01 | +0.00 |
| 정적 com.google.genai.JsonSerializable.objectMapper | 0.00 | 0.99 | 0.99 | +0.00 |
| 스레드 org.springframework.kafka.KafkaListenerEndpointContainer##-#-C-# 지역 변수(실행 중) | 0.37 | 0.98 | 0.75 | +0.00 |
| 클래스 org.hibernate.grammars.hql.HqlParser | 0.92 | 0.96 | 0.96 | +0.00 |
| Hibernate 메타모델(MetadataImpl) | 0.84 | 0.84 | 0.84 | +0.00 |
| 정적 org.springframework.boot.loader.zip.ZipContent.cache | 0.81 | 0.81 | 0.81 | +0.00 |
| 이름 없음: org.springframework.data.jpa.mapping.JpaMetamodelMappingContext | 0.00 | 0.75 | 0.75 | +0.00 |
| 정적 sun.security.provider.X509Factory.certCache | 0.67 | 0.52 | 0.52 | +0.00 |
| 빈 prometheusMeterRegistry | 0.45 | 0.66 | 0.66 | +0.00 |
| Micrometer 레지스트리 | 0.46 | 0.65 | 0.65 | +0.00 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._sharedContextCache | 0.65 | 0.65 | 0.65 | +0.00 |
| 빈 requestMappingHandlerMapping | 0.60 | 0.41 | 0.47 | +0.00 |
| 정적 org.hibernate.grammars.hql.HqlParser._sharedContextCache | 0.56 | 0.59 | 0.59 | +0.00 |
| 공유: Micrometer 레지스트리 + 빈 prometheusMeterRegistry | 0.22 | 0.52 | 0.52 | +0.00 |
| 이름 없음: org.apache.kafka.common.telemetry.internals.ClientTelemetryReporter | 0.40 | 0.47 | 0.47 | +0.00 |
| 이름 없음: java.lang.invoke.LambdaForm | 0.16 | 0.41 | 0.42 | +0.00 |
| 정적 java.util.ResourceBundle.cacheList | 0.38 | 0.40 | 0.40 | +0.00 |
| 빈 handlerExceptionResolver | 0.00 | 0.39 | 0.39 | +0.00 |
| 이름 없음: java.util.jar.Manifest | 0.37 | 0.37 | 0.37 | +0.00 |
| 이름 없음: jdk.proxy2.$Proxy203 | 0.33 | 0.36 | 0.36 | +0.00 |
| 이름 없음: org.springframework.boot.loader.jar.ManifestInfo | 0.32 | 0.32 | 0.32 | +0.00 |
| 이름 없음: jdk.proxy2.$Proxy193 | 0.28 | 0.30 | 0.30 | +0.00 |
| Hibernate SessionFactory | 0.27 | 0.30 | 0.30 | +0.00 |

### r4-ps

| 묶음 | idle | u50 | u100 | u150 | stop30 | stop180 | 150명 - 부하 없음 |
|---|---|---|---|---|---|---|---|
| Tomcat 요청 처리기 | 0.08 | 10.02 | 16.13 | 24.13 | 16.36 | 16.36 | +24.05 |
| 그 밖 작은 묶음(각 64KiB 밑) | 16.22 | 20.16 | 20.37 | 20.33 | 19.96 | 19.77 | +4.11 |
| 클래스 객체 필드와 문자열 표(덤프에 간선 없음) | 8.69 | 8.62 | 4.54 | 4.46 | 8.52 | 4.56 | -4.23 |
| Spring 빈 공장(이름 있는 빈 밖) | 7.48 | 5.61 | 5.61 | 5.61 | 5.61 | 5.61 | -1.87 |
| Tomcat 연결(NioSocketWrapper) | 0.00 | 2.04 | 4.15 | 5.44 | 0.00 | 0.00 | +5.44 |
| 스레드 http-nio-#-exec-# 지역 변수(실행 중) | 0.36 | 1.60 | 2.41 | 5.17 | 0.00 | 0.00 | +4.81 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA | 3.79 | 3.79 | 3.79 | 3.79 | 3.79 | 3.79 | +0.00 |
| 정적 org.hibernate.grammars.hql.HqlParser._decisionToDFA | 3.29 | 3.69 | 3.69 | 3.69 | 3.69 | 3.69 | +0.40 |
| Postgres 연결(PgConnection) | 0.46 | 0.96 | 1.39 | 0.26 | 3.07 | 3.07 | -0.20 |
| 이름 없음: java.lang.String | 2.29 | 2.56 | 2.61 | 2.54 | 2.54 | 2.54 | +0.25 |
| 스레드 http-nio-#-exec-# | 0.00 | 1.38 | 1.80 | 2.52 | 1.11 | 0.09 | +2.52 |
| 스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) | 0.00 | 0.00 | 2.42 | 0.00 | 0.00 | 0.00 | +0.00 |
| Hibernate 쿼리 해석 캐시 | 0.43 | 1.73 | 1.78 | 1.83 | 1.87 | 1.87 | +1.40 |
| 클래스 로더 org.springframework.boot.loader.launch.LaunchedClassLoader | 1.77 | 1.85 | 1.86 | 1.86 | 1.86 | 1.86 | +0.09 |
| 빈 org.springframework.context.annotation.ConfigurationClassPostProcessor.importRegistry | 1.29 | 1.29 | 1.29 | 1.29 | 1.29 | 1.29 | +0.00 |
| 정적 java.lang.invoke.MethodType.internTable | 0.85 | 1.14 | 1.22 | 1.23 | 1.23 | 1.23 | +0.38 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$PlatformClassLoader | 1.00 | 1.10 | 1.10 | 1.10 | 1.10 | 1.10 | +0.10 |
| 클래스 로더 jdk.internal.loader.ClassLoaders$AppClassLoader | 1.00 | 1.07 | 1.07 | 1.07 | 1.07 | 1.07 | +0.07 |
| 클래스 org.springframework.data.jpa.repository.query.HqlParser | 1.07 | 1.07 | 1.07 | 1.07 | 1.07 | 1.07 | +0.00 |
| Hibernate 엔티티 영속기 | 1.03 | 1.00 | 1.00 | 0.98 | 1.00 | 0.99 | -0.05 |
| 빈 jacksonJsonMapper | 0.00 | 0.97 | 1.02 | 1.02 | 1.02 | 1.02 | +1.02 |
| 스레드 org.springframework.kafka.KafkaListenerEndpointContainer##-#-C-# 지역 변수(실행 중) | 0.37 | 0.49 | 0.63 | 0.62 | 0.79 | 1.01 | +0.25 |
| 정적 com.google.genai.JsonSerializable.objectMapper | 0.00 | 0.99 | 0.99 | 0.99 | 0.99 | 0.99 | +0.99 |
| 클래스 org.hibernate.grammars.hql.HqlParser | 0.92 | 0.96 | 0.96 | 0.96 | 0.96 | 0.96 | +0.04 |
| Hibernate 메타모델(MetadataImpl) | 0.84 | 0.83 | 0.84 | 0.84 | 0.84 | 0.84 | -0.00 |
| 정적 org.springframework.boot.loader.zip.ZipContent.cache | 0.81 | 0.81 | 0.81 | 0.81 | 0.81 | 0.81 | +0.00 |
| 이름 없음: org.springframework.data.jpa.mapping.JpaMetamodelMappingContext | 0.00 | 0.76 | 0.76 | 0.76 | 0.76 | 0.76 | +0.76 |
| 정적 sun.security.provider.X509Factory.certCache | 0.67 | 0.52 | 0.52 | 0.52 | 0.52 | 0.52 | -0.15 |
| 빈 prometheusMeterRegistry | 0.45 | 0.65 | 0.66 | 0.67 | 0.67 | 0.67 | +0.22 |
| Micrometer 레지스트리 | 0.46 | 0.63 | 0.49 | 0.65 | 0.65 | 0.65 | +0.19 |
| 정적 org.springframework.data.jpa.repository.query.HqlParser._sharedContextCache | 0.65 | 0.65 | 0.65 | 0.65 | 0.65 | 0.65 | +0.00 |
| 빈 requestMappingHandlerMapping | 0.60 | 0.40 | 0.36 | 0.39 | 0.42 | 0.46 | -0.21 |
| 정적 org.hibernate.grammars.hql.HqlParser._sharedContextCache | 0.56 | 0.59 | 0.59 | 0.59 | 0.59 | 0.59 | +0.03 |
| 스레드 http-nio-#-exec-# 지역 변수(입장 대기) | 0.00 | 0.00 | 0.22 | 0.53 | 0.00 | 0.00 | +0.53 |
| 공유: Micrometer 레지스트리 + 빈 prometheusMeterRegistry | 0.21 | 0.47 | 0.48 | 0.52 | 0.52 | 0.52 | +0.31 |
| 이름 없음: org.apache.kafka.common.telemetry.internals.ClientTelemetryReporter | 0.40 | 0.47 | 0.47 | 0.47 | 0.47 | 0.47 | +0.07 |
| Caffeine 캐시 ← 스레드 http-nio-#-exec-# 지역 변수(실행 중) | 0.00 | 0.00 | 0.46 | 0.16 | 0.00 | 0.00 | +0.16 |
| 이름 없음: java.lang.invoke.LambdaForm | 0.15 | 0.37 | 0.39 | 0.42 | 0.43 | 0.43 | +0.26 |
| 이름 없음: java.lang.VirtualThread | 0.00 | 0.21 | 0.39 | 0.42 | 0.00 | 0.00 | +0.42 |
| 정적 java.util.ResourceBundle.cacheList | 0.38 | 0.40 | 0.40 | 0.40 | 0.40 | 0.40 | +0.02 |

## M2 두 회차 순위

| 시점 | 무엇 | r1 | r2 | 순위 같음 |
|---|---|---|---|---|
| u50 | 상위 5 | 클래스 객체 필드와 문자열 표(덤프에 간선 없음) 9.1<br>Tomcat 요청 처리기 8.7<br>Spring 빈 공장(이름 있는 빈 밖) 5.6<br>정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA 3.8<br>정적 org.hibernate.grammars.hql.HqlParser._decisionToDFA 3.7 | Tomcat 요청 처리기 8.8<br>Spring 빈 공장(이름 있는 빈 밖) 5.6<br>클래스 객체 필드와 문자열 표(덤프에 간선 없음) 4.6<br>정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA 3.8<br>정적 org.hibernate.grammars.hql.HqlParser._decisionToDFA 3.7 | False |
| u50 | 늘어난 상위 5 | Tomcat 요청 처리기 8.6<br>스레드 http-nio-#-exec-# 지역 변수(실행 중) 3.6<br>Tomcat 연결(NioSocketWrapper) 2.3<br>Hibernate 쿼리 해석 캐시 1.2<br>스레드 http-nio-#-exec-# 1.2 | Tomcat 요청 처리기 8.6<br>스레드 http-nio-#-exec-# 지역 변수(실행 중) 3.6<br>Tomcat 연결(NioSocketWrapper) 2.1<br>Hibernate 쿼리 해석 캐시 1.2<br>스레드 http-nio-#-exec-# 1.2 | True |
| u100 | 상위 5 | Tomcat 요청 처리기 20.4<br>Spring 빈 공장(이름 있는 빈 밖) 5.6<br>스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) 4.6<br>클래스 객체 필드와 문자열 표(덤프에 간선 없음) 4.6<br>정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA 3.8 | Tomcat 요청 처리기 21.8<br>스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) 7.0<br>Spring 빈 공장(이름 있는 빈 밖) 5.6<br>클래스 객체 필드와 문자열 표(덤프에 간선 없음) 4.6<br>정적 org.springframework.data.jpa.repository.query.HqlParser._decisionToDFA 3.8 | True |
| u100 | 늘어난 상위 5 | Tomcat 요청 처리기 20.3<br>스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) 4.6<br>Tomcat 연결(NioSocketWrapper) 3.5<br>스레드 http-nio-#-exec-# 지역 변수(실행 중) 2.2<br>스레드 http-nio-#-exec-# 2.2 | Tomcat 요청 처리기 21.6<br>스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) 6.2<br>Tomcat 연결(NioSocketWrapper) 3.7<br>스레드 http-nio-#-exec-# 지역 변수(실행 중) 3.6<br>스레드 http-nio-#-exec-# 2.4 | True |
| u150 | - | 있음 | 없음 | 판정 못 함 |

## S1 멈춘 뒤 돌아옴과 계속 남음 (150명 대비)

150명 값이 없는 회차(부하 중 덤프 없이 돌린 S1 회차)는 r1의 150명 덤프를 150명 열에 쓴다.

| 회차 | 묶음 | 부하 없음 | 150명 | 멈춘 뒤 30초 | 멈춘 뒤 180초 | 판정 |
|---|---|---|---|---|---|---|
| r3-s1 | **살아 있는 힙 합** | 66.4 | 117.9 | 94.9 | 96.0 | - |
| r3-s1 | Tomcat 요청 처리기 | 0.16 | 22.88 | 16.37 | 16.37 | 계속 남음 |
| r3-s1 | 스레드 http-nio-#-exec-# 지역 변수(/actuator/prometheus 응답 만들기) | 0.00 | 10.00 | 0.00 | 0.00 | 돌아옴 |
| r3-s1 | 그 밖 작은 묶음(각 64KiB 밑) | 16.29 | 20.26 | 20.21 | 19.95 | 계속 남음 |
| r3-s1 | 스레드 http-nio-#-exec-# 지역 변수(실행 중) | 0.00 | 3.94 | 0.00 | 0.00 | 돌아옴 |
| r3-s1 | Tomcat 연결(NioSocketWrapper) | 0.00 | 2.87 | 0.00 | 0.00 | 돌아옴 |
| r3-s1 | Postgres 연결(PgConnection) | 0.50 | 0.26 | 2.99 | 2.97 | 계속 남음 |
| r3-s1 | 스레드 http-nio-#-exec-# | 0.00 | 2.46 | 1.33 | 0.44 | 돌아옴 |
| r3-s1 | Hibernate 쿼리 해석 캐시 | 0.43 | 1.80 | 1.86 | 1.87 | 계속 남음 |
| r3-s1 | 빈 jacksonJsonMapper | 0.00 | 1.02 | 1.01 | 1.01 | 계속 남음 |
| r3-s1 | 정적 com.google.genai.JsonSerializable.objectMapper | 0.00 | 0.99 | 0.99 | 0.99 | 계속 남음 |
| r3-s1 | 이름 없음: org.springframework.data.jpa.mapping.JpaMetamodelMappingContext | 0.00 | 0.75 | 0.75 | 0.75 | 계속 남음 |
| r3-s1 | 스레드 http-nio-#-exec-# 지역 변수(입장 대기) | 0.00 | 0.52 | 0.00 | 0.00 | 돌아옴 |
| r4-ps | **살아 있는 힙 합** | 66.3 | 112.9 | 98.6 | 93.5 | - |
| r4-ps | Tomcat 요청 처리기 | 0.08 | 24.13 | 16.36 | 16.36 | 계속 남음 |
| r4-ps | Tomcat 연결(NioSocketWrapper) | 0.00 | 5.44 | 0.00 | 0.00 | 돌아옴 |
| r4-ps | 스레드 http-nio-#-exec-# 지역 변수(실행 중) | 0.36 | 5.17 | 0.00 | 0.00 | 돌아옴 |
| r4-ps | 그 밖 작은 묶음(각 64KiB 밑) | 16.22 | 20.33 | 19.96 | 19.77 | 계속 남음 |
| r4-ps | Postgres 연결(PgConnection) | 0.46 | 0.26 | 3.07 | 3.07 | 계속 남음 |
| r4-ps | 스레드 http-nio-#-exec-# | 0.00 | 2.52 | 1.11 | 0.09 | 돌아옴 |
| r4-ps | Hibernate 쿼리 해석 캐시 | 0.43 | 1.83 | 1.87 | 1.87 | 계속 남음 |
| r4-ps | 빈 jacksonJsonMapper | 0.00 | 1.02 | 1.02 | 1.02 | 계속 남음 |
| r4-ps | 정적 com.google.genai.JsonSerializable.objectMapper | 0.00 | 0.99 | 0.99 | 0.99 | 계속 남음 |
| r4-ps | 이름 없음: org.springframework.data.jpa.mapping.JpaMetamodelMappingContext | 0.00 | 0.76 | 0.76 | 0.76 | 계속 남음 |
| r4-ps | 스레드 org.springframework.kafka.KafkaListenerEndpointContainer##-#-C-# 지역 변수(실행 중) | 0.37 | 0.62 | 0.79 | 1.01 | 계속 남음 |
| r4-ps | 스레드 http-nio-#-exec-# 지역 변수(입장 대기) | 0.00 | 0.53 | 0.00 | 0.00 | 돌아옴 |

## S2 덤프 구간을 뺀 응답 시간

| 회차 | 사용자 | 요청 | 뺀 요청 | p50 ms(뺀 전 → 뺌) | p95 ms(뺀 전 → 뺌) | 503 %(뺌) | Full | Full 뒤 Old MiB |
|---|---|---|---|---|---|---|---|---|
| r1 | 50 | 4848 | 119 | 131.7 → 121.4 | 1558.9 → 1313.5 | 0.57 | 16 | 92.2 |
| r1 | 100 | 6510 | 212 | 2848.3 → 2772.6 | 7568.7 → 6675.0 | 13.19 | 194 | 96.0 |
| r1 | 150 | 6476 | 309 | 1259.4 → 1187.5 | 10702.2 → 10348.0 | 53.69 | 190 | 96.0 |
| r2 | 50 | 4886 | 112 | 103.2 → 101.0 | 1238.1 → 1004.1 | 0.61 | 12 | 93.1 |
| r2 | 100 | 5432 | 237 | 3273.2 → 3184.9 | 7726.5 → 6800.2 | 12.24 | 178 | 96.0 |
| r2 | 150 | 0 | 0 | None → None | None → None | None | 0 | None |
| r3-s1 | 50 | 4918 | 0 | 106.4 → 106.4 | 1087.9 → 1087.9 | 0.51 | 11 | 93.2 |
| r3-s1 | 100 | 6641 | 0 | 2899.4 → 2899.4 | 6584.6 → 6584.6 | 13.0 | 190 | 96.0 |
| r3-s1 | 150 | 8102 | 0 | 1081.5 → 1081.5 | 10466.3 → 10466.3 | 53.05 | 205 | 96.0 |
| r4-ps | 50 | 4867 | 79 | 101.5 → 100.8 | 1333.8 → 1148.7 | 0.5 | 12 | 93.8 |
| r4-ps | 100 | 9189 | 235 | 355.6 → 338.4 | 1706.0 → 1432.3 | 1.4 | 104 | 96.0 |
| r4-ps | 150 | 10835 | 357 | 2273.3 → 2243.3 | 4265.4 → 4094.6 | 15.13 | 145 | 96.0 |

| 회차 | 시점 | 덤프 구간 초 | 그 안 GC | GC 멈춘 ms | 덤프 GC 뒤 힙 MiB |
|---|---|---|---|---|---|
| r1 | idle | 3.7 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 923.3 | 66 |
| r1 | u50 | 5.86 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1115.1 | 94 |
| r1 | u100 | 9.14 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1046.0 | 111 |
| r1 | u150 | 9.47 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1037.6 | 117 |
| r2 | idle | 3.39 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 911.1 | 66 |
| r2 | u50 | 6.18 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1300.2 | 89 |
| r2 | u100 | 8.85 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1308.9 | 114 |
| r3-s1 | idle | 3.34 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 743.8 | 66 |
| r3-s1 | stop30 | 6.0 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1056.2 | 94 |
| r3-s1 | stop180 | 5.31 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 927.7 | 96 |
| r4-ps | idle | 5.1 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 825.3 | 66 |
| r4-ps | u50 | 4.79 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1133.3 | 93 |
| r4-ps | u100 | 6.36 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1109.7 | 103 |
| r4-ps | u150 | 7.76 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 1128.0 | 112 |
| r4-ps | stop30 | 4.21 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 929.0 | 98 |
| r4-ps | stop180 | 3.9 | Heap Inspection Initiated GC, Heap Dump Initiated GC | 841.3 | 93 |
