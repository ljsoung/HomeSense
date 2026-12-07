package com.jiseong.homesense.batch.scheduler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import com.jiseong.homesense.batch.collector.ApiCallThrottle;
import com.jiseong.homesense.batch.collector.ApiResponseXml;
import com.jiseong.homesense.batch.collector.DatasetPage;
import com.jiseong.homesense.batch.collector.DatasetRegistry;
import com.jiseong.homesense.batch.collector.OpenApiResponseException;
import com.jiseong.homesense.batch.collector.OpenApiResultCodeException;
import com.jiseong.homesense.batch.collector.RealEstateApiCollector;
import com.jiseong.homesense.batch.entity.BatchLog;
import com.jiseong.homesense.batch.errorhandler.CollectRequest;
import com.jiseong.homesense.batch.errorhandler.ErrorCodeJudgment;
import com.jiseong.homesense.batch.errorhandler.RetryFailureDetail;
import com.jiseong.homesense.batch.errorhandler.RetryOutcome;
import com.jiseong.homesense.batch.errorhandler.RetryQueueManager;
import com.jiseong.homesense.batch.geocoding.ComplexGeocodingService;
import com.jiseong.homesense.batch.loader.LoadResult;
import com.jiseong.homesense.batch.loader.TradeIngestionPipeline;
import com.jiseong.homesense.batch.notifier.NotificationTriggerContext;
import com.jiseong.homesense.batch.notifier.WatchConditionEvaluator;
import com.jiseong.homesense.batch.repository.BatchLogRepository;
import com.jiseong.homesense.common.config.BatchSchedulerProperties;
import com.jiseong.homesense.common.config.GeocodingProperties;
import com.jiseong.homesense.common.logging.AuditLogger;
import com.jiseong.homesense.region.repository.LegalDistrictCodeRepository;
import com.jiseong.homesense.trade.entity.DealCategory;
import com.jiseong.homesense.trade.entity.HousingType;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * BAT-SCH-01(2/2). 시군구(약 250여 개) × 계약월(전월+당월) × 주택유형 × 거래유형 조합을 순회하며
 * BAT-CLC-01(RealEstateApiCollector)을 호출하는 실행 루프 제어기. 30 TPS 제한을 넘지 않도록
 * throttle()로 호출 간격을 조절하고, 조합 단위 실패는 건너뛰되 서비스키 오류(30/31)가 연속으로
 * 쌓이면 전체를 조기 중단한다. RETRY 판정(resultCode 01/02/04/05/22)과 data.go.kr의 HTTP
 * 오류(429/5xx)·커넥션 타임아웃 같은 전송 계층 실패(RestClientException)는 그 자리에서 블로킹
 * 재시도하지 않고 BAT-ERR-01(RetryQueueManager)의 큐에 적재만 해두고 다음 조합으로 즉시 넘어간다 —
 * 전체 조합 순회가 끝난 뒤 큐를 한 번에 처리해 분 단위 백오프가 순회 자체를 지연시키지 않게 한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class BatchExecutionOrchestrator {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private static final DateTimeFormatter DEAL_YMD_FORMATTER = DateTimeFormatter.ofPattern("yyyyMM");

    /**
     * 서비스키 오류(30/31)가 단발성 오탐일 가능성을 배제하기 위한 연속 발생 임계치.
     * 실제로 키가 무효/만료면 다음 조합에서도 같은 오류가 반복되므로 몇 건 안에 이 값에 도달한다.
     */
    private static final int CONSECUTIVE_AUTH_FAILURE_THRESHOLD = 3;

    private static final int RESULT_MESSAGE_MAX_LENGTH = 200;

    private final LegalDistrictCodeRepository legalDistrictCodeRepository;
    private final RealEstateApiCollector collector;
    private final DatasetRegistry datasetRegistry;
    private final BatchLogRepository batchLogRepository;
    private final BatchSchedulerProperties batchSchedulerProperties;
    private final ApplicationEventPublisher eventPublisher;
    private final ApiCallThrottle apiCallThrottle;
    private final RetryQueueManager retryQueueManager;
    private final AuditLogger auditLogger;
    private final TradeIngestionPipeline tradeIngestionPipeline;
    private final WatchConditionEvaluator watchConditionEvaluator;
    private final ComplexGeocodingService complexGeocodingService;
    private final GeocodingProperties geocodingProperties;

    private int consecutiveAbortBatchCount = 0;

    /** 이번 런에 적재된 거래가 참조한 단지·법정동 — BAT-NTF-01 평가 범위. 런마다 초기화한다. */
    private final Set<Long> touchedComplexIds = new LinkedHashSet<>();
    private final Set<String> touchedLegalDongCds = new LinkedHashSet<>();

    /** 전월세가 다시 받는 계약월 수(당월 포함) — 신고 기한(계약 후 30일)을 덮는 전월+당월. */
    static final int RENT_RECOLLECT_MONTHS = 2;

    /**
     * targetMonth를 끝으로 하는 최근 계약월을 거래유형별로 재수집한다. 국토부 자료가 계약일 기준으로 소급 등록되는 특성(지연
     * 신고) 때문에 당월 한 달만 보면 최근 신고분을 놓친다 — 전월세는 전월+당월. 매매는 등기일·해제 여부가 계약 후 몇 달에
     * 걸쳐 채워지므로 {@code saleRecollectMonths}(기본 6)개월을 다시 받아 upsert로 갱신한다(CLAUDE.md "BAT-SCH-01 매매
     * 재수집 범위" 절). 재수집은 dedup_hash가 같아 새 행을 만들지 않고 등기·해제·동 열만 갱신한다.
     */
    void orchestrate(YearMonth targetMonth) {
        // BAT-NTF-01의 "이번 런에 신규 INSERT된 거래" 기준. trade.created_at과 같은 시간 소스여야 한다 —
        // TradeChunkLoader가 LocalDateTime.now()(JVM 기본 타임존)를 넣으므로 여기서도 그대로 쓴다(D2).
        LocalDateTime runStartedAt = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDate runDate = LocalDate.now(KST);
        List<String> sggCds = legalDistrictCodeRepository.findDistinctActiveSggCd();
        Map<DealCategory, List<YearMonth>> monthsByCategory = new EnumMap<>(DealCategory.class);
        monthsByCategory.put(DealCategory.SALE, recentMonths(targetMonth, batchSchedulerProperties.saleRecollectMonths()));
        monthsByCategory.put(DealCategory.RENT, recentMonths(targetMonth, RENT_RECOLLECT_MONTHS));

        touchedComplexIds.clear();
        touchedLegalDongCds.clear();
        boolean completed = false;
        try {
            completed = runCombinations(sggCds, monthsByCategory);
        } finally {
            // 순회가 어떤 경로로 끝나든(정상, CriticalBatchException 조기 중단, 그 밖의 예외 — 인터럽트·batch_log
            // 저장 실패 등) 그때까지 커밋된 거래는 평가한다. 이번 런에 평가하지 않으면 다음 런 시작 시각이 더 늦어
            // 그 거래들은 영영 "신규"로 잡히지 않는다(BAT-NTF-01 J1). 평가는 예외를 흡수하므로 원래 예외는 그대로 나간다.
            // 설계서 6.3절 순서대로 적재 → 지오코딩(BAT-GEO-01) → 조건평가(BAT-NTF-01)다.
            geocodeMissingCoordinates();
            evaluateWatchConditions(runStartedAt, runDate);
        }
        if (!completed) {
            return;
        }

        log.info("BAT-SCH-01 조합 순회 완료: targetMonth={}, 대상 코드 수={}", targetMonth, sggCds.size());
        eventPublisher.publishEvent(new TradeCollectionCompletedEvent(targetMonth));
    }

    /**
     * lawd_cd 커버리지 공백 소급 수집(백필) 전용 — 정규 순회({@link #orchestrate(YearMonth)})와 달리
     * 임의의 시군구·계약월 조합만 골라 돈다. {@code TradeCollectionCompletedEvent}는 "정규 일일
     * 사이클이 이 targetMonth까지 끝났다"는 의미를 갖는데, 백필은 대응하는 단일 targetMonth 개념이
     * 없어(여러 달을 한 번에 순회) 이 이벤트를 발행하지 않는다 — 향후 이 이벤트에 리스너가 붙었을 때
     * 백필 실행을 정규 사이클 완료로 오인시키지 않기 위함이다.
     */
    void orchestrateBackfill(List<String> sggCds, List<YearMonth> months) {
        // 백필은 BAT-NTF-01을 부르지 않는다 — 대량 소급 적재가 알림 폭주를 일으키지 않게 한다(D10).
        Map<DealCategory, List<YearMonth>> monthsByCategory = new EnumMap<>(DealCategory.class);
        for (DealCategory dealCategory : DealCategory.values()) {
            monthsByCategory.put(dealCategory, months);
        }
        boolean completed = runCombinations(sggCds, monthsByCategory);
        if (completed) {
            log.info("BAT-SCH-01 백필 조합 순회 완료: 대상 코드 수={}, 대상 월 수={}", sggCds.size(), months.size());
        }
    }

    /**
     * BAT-NTF-01 호출. 알림 평가가 실패해도 이미 끝난 수집 결과(batch_log)와 완료 이벤트, 순회에서 나온 원래 예외에
     * 영향을 주지 않도록 예외를 여기서 흡수한다(NFR-5, D9).
     *
     * <p>순회가 인터럽트로 끝났다면(BatchInterruptedException — ApiCallThrottle·RetryQueueManager가 인터럽트 상태를 다시
     * 세운 채 던진다) 그 상태로는 평가의 DB 접근(커넥션 획득)이 곧바로 실패한다. 평가하는 동안만 인터럽트 상태를 비우고
     * 끝나면 되돌려, 호출자는 여전히 인터럽트를 본다.
     */
    /**
     * BAT-GEO-01. 좌표 없는 단지만 처리한다. 단지 마스터는 재적재 때만 늘어나므로 평소엔 거의 0건이고, 남은 기존 단지가
     * 있으면(백필이 일일 상한에서 멈춘 경우) 이어서 처리한다. 지오코딩 실패가 수집 결과나 BAT-NTF-01 평가를 막지 않게
     * 예외를 흡수한다. 종료 신호로 인터럽트된 런이면 건너뛴다 — 좌표는 다음 런에 채워도 된다.
     */
    private void geocodeMissingCoordinates() {
        if (!geocodingProperties.scheduledEnabled() || Thread.currentThread().isInterrupted()) {
            return;
        }
        try {
            complexGeocodingService.run(Integer.MAX_VALUE);
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("programId", "BAT-GEO-01")
                    .setCause(e)
                    .log("BAT-GEO-01 지오코딩 실패 — 수집 결과에는 영향 없음");
        }
    }

    private void evaluateWatchConditions(LocalDateTime runStartedAt, LocalDate runDate) {
        boolean interrupted = Thread.interrupted();
        try {
            watchConditionEvaluator.evaluateAfterLoad(new NotificationTriggerContext(
                    runStartedAt, runDate, touchedComplexIds, touchedLegalDongCds));
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("programId", "BAT-NTF-01")
                    .setCause(e)
                    .log("BAT-NTF-01 알림 평가 실패 — 수집 결과에는 영향 없음");
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 조합 순회의 공통 본체. 이전 실행이 어떤 이유로든(CriticalBatchException 외의 예외, 프로세스
     * 재기동 등) 큐를 비우지 못하고 끝났을 가능성에 대비해, 새 실행은 항상 빈 큐로 시작한다는 불변식을
     * 여기서 보장한다 — CriticalBatchException catch 블록의 clear() 호출과 완전히 중복되지만(정상
     * 종료 후엔 빈 큐를 비우는 no-op), 둘 중 하나가 나중에 빠지더라도 다른 하나가 안전망 역할을
     * 계속하도록 이중화한다.
     *
     * @return 조기 중단 없이 끝까지 순회했으면 true, CriticalBatchException으로 중단됐으면 false
     */
    private boolean runCombinations(List<String> sggCds, Map<DealCategory, List<YearMonth>> monthsByCategory) {
        retryQueueManager.clear().forEach(this::logRetryAbandoned);

        List<HousingType> housingTypes = batchSchedulerProperties.housingTypes();
        // 시군구마다 계약월 오름차순으로, 그 달을 받는 거래유형만 돈다(매매 범위가 전월세보다 길다).
        SortedSet<YearMonth> months = new TreeSet<>();
        monthsByCategory.values().forEach(months::addAll);
        consecutiveAbortBatchCount = 0;

        try {
            for (String sggCd : sggCds) {
                for (YearMonth month : months) {
                    String dealYmd = month.format(DEAL_YMD_FORMATTER);
                    for (HousingType housingType : housingTypes) {
                        for (DealCategory dealCategory : DealCategory.values()) {
                            if (monthsByCategory.getOrDefault(dealCategory, List.of()).contains(month)) {
                                processCombination(housingType, dealCategory, sggCd, dealYmd);
                            }
                        }
                    }
                }
            }
            retryQueueManager.processRetryQueue(this::attemptRetry, this::logRetryExhausted);
            return true;
        } catch (CriticalBatchException e) {
            auditLogger.logBatchFailure("BAT-SCH-01", e);
            // 조기 중단으로 processRetryQueue()에 도달하지 못했다 — 그때까지 큐에 쌓인 항목을
            // 비우지 않으면 싱글턴인 RetryQueueManager에 그대로 남아 다음 배치 사이클의 큐와
            // 뒤섞인다(계약월 축이 이동해 이미 범위를 벗어난 dealYmd를 재수집할 수도 있다).
            retryQueueManager.clear().forEach(this::logRetryAbandoned);
            return false;
        }
    }

    /** targetMonth를 끝으로 하는 최근 {@code count}개 계약월(오름차순). */
    static List<YearMonth> recentMonths(YearMonth targetMonth, int count) {
        List<YearMonth> months = new ArrayList<>(count);
        for (int i = count - 1; i >= 0; i--) {
            months.add(targetMonth.minusMonths(i));
        }
        return months;
    }

    /**
     * 호출 간 최소 지연을 적용한다(30 TPS 대응). 실제 요청은 RealEstateApiCollector가 데이터셋·페이지
     * 단위로 여러 번 내보낼 수 있으므로, 여기서 쓰는 ApiCallThrottle은 RealEstateApiCollector와
     * 같은 싱글턴 인스턴스를 공유한다 — 그래야 조합 경계뿐 아니라 그 안의 모든 실제 HTTP 요청까지
     * 하나의 시계로 간격이 지켜진다.
     */
    void throttle() {
        apiCallThrottle.throttle();
    }

    private void processCombination(HousingType housingType, DealCategory dealCategory, String sggCd, String dealYmd) {
        throttle();
        try {
            ApiResponseXml response = collector.collect(housingType, dealCategory, sggCd, dealYmd);
            consecutiveAbortBatchCount = 0;
            logSuccess(housingType, dealCategory, sggCd, dealYmd, response);
        } catch (OpenApiResultCodeException e) {
            if (e.judgment() == ErrorCodeJudgment.RETRY) {
                // 지금 당장 블로킹으로 재시도하지 않고 큐에 적재만 해두고 다음 조합으로 넘어간다 —
                // 실제 재시도는 전체 순회가 끝난 뒤 RetryQueueManager.processRetryQueue()가 수행한다.
                consecutiveAbortBatchCount = 0;
                retryQueueManager.enqueueRetry(new CollectRequest(housingType, dealCategory, sggCd, dealYmd));
                return;
            }
            handleResultCodeFailure(housingType, dealCategory, sggCd, dealYmd, e);
        } catch (OpenApiResponseException e) {
            // 응답 구조 자체를 못 읽은 경우라 어느 데이터셋인지 정확히 알 수 없다 — 조합의 대표(첫)
            // 데이터셋으로 귀속시켜 기록한다.
            logStructuralFailure(housingType, dealCategory, sggCd, dealYmd, e.getMessage());
        } catch (RestClientException e) {
            // data.go.kr의 HTTP 오류(429/5xx)·커넥션 타임아웃/리셋 등 전송 계층 실패. resultCode 자체를
            // 못 받았으므로 OpenApiResultCodeException/OpenApiResponseException 어느 쪽에도 안 걸리지만,
            // 재시도로 회복 가능한 일시적 오류라는 성격은 RETRY 판정과 같아 마찬가지로 큐에 적재한다.
            consecutiveAbortBatchCount = 0;
            retryQueueManager.enqueueRetry(new CollectRequest(housingType, dealCategory, sggCd, dealYmd));
        }
    }

    /**
     * RetryQueueManager가 백오프 이후 재시도할 때 호출하는 콜백. resolved()면 큐에서 제거되고
     * (성공했거나 더 이상 RETRY 대상이 아님), 아니면 이번 시도에서 관측한 실제 API 오류
     * (datasetId·resultCode·message)를 failureDetail에 담아 돌려준다 — 재시도가 결국 소진될
     * 경우 이 정보가 logRetryExhausted까지 전달돼 batch_log에 "N/A" 대신 실제 오류가 남는다.
     */
    private RetryOutcome attemptRetry(CollectRequest request) {
        try {
            ApiResponseXml response = collector.collect(
                    request.housingType(), request.dealCategory(), request.sggCd(), request.dealYmd());
            consecutiveAbortBatchCount = 0;
            logSuccess(request.housingType(), request.dealCategory(), request.sggCd(), request.dealYmd(), response);
            return RetryOutcome.success();
        } catch (OpenApiResultCodeException e) {
            if (e.judgment() == ErrorCodeJudgment.RETRY) {
                return RetryOutcome.stillFailing(new RetryFailureDetail(e.datasetId(), e.resultCode(), e.getMessage()));
            }
            handleResultCodeFailure(request.housingType(), request.dealCategory(), request.sggCd(), request.dealYmd(), e);
            return RetryOutcome.success();
        } catch (OpenApiResponseException e) {
            logStructuralFailure(request.housingType(), request.dealCategory(), request.sggCd(), request.dealYmd(),
                    e.getMessage());
            return RetryOutcome.success();
        } catch (RestClientException e) {
            // 전송 계층 실패는 특정 데이터셋의 API 오류가 아니라 datasetId·resultCode로 귀속시킬
            // 수 없다 — 메시지만 보존하고, 최종 소진 시엔 대표 데이터셋과 "N/A"로 기록된다.
            return RetryOutcome.stillFailing(RetryFailureDetail.generic(e.getMessage()));
        }
    }

    /**
     * 재시도 큐의 backoffSchedule을 소진했거나(최대 재시도 횟수 초과), RetryQueueManager의
     * 대기 예산(maxTotalWaitMinutes)을 넘어 더 이상 대기·재시도하지 않고 넘어온 최종 실패.
     * detail에 실제 API 오류(datasetId·resultCode)가 남아 있으면 그대로 batch_log에 기록해,
     * 어떤 데이터셋의 어떤 오류로 재시도가 실패했는지 보존한다 — 전송 계층 실패나 한 번도
     * 시도되지 못한 채 대기 예산을 넘긴 경우에만 대표 데이터셋과 "N/A"로 대체한다. 같은 조합은
     * 다음 배치 사이클(익일 재수집)에서 자연히 다시 시도된다.
     */
    private void logRetryExhausted(CollectRequest request, RetryFailureDetail detail) {
        consecutiveAbortBatchCount = 0;
        logFailure(request.housingType(), request.dealCategory(), request.sggCd(), request.dealYmd(),
                resolveDatasetId(request, detail), resolveResultCode(detail),
                appendRolloverNote(detail, "재시도 소진 또는 재시도 대기 예산 초과 — 다음 배치 사이클로 이월"));
    }

    /**
     * 배치가 CriticalBatchException으로 조기 중단돼 처리되지 못한 채 재시도 큐에서 비워진
     * 요청. 중단 전에 이미 한 번 이상 재시도돼 실제 API 오류를 관측했다면(pending.lastFailure())
     * 그 정보를 그대로 기록하고, 아직 한 번도 시도되지 못했다면 대표 데이터셋과 "N/A"로
     * 대체한다. 큐에 그대로 남겨두면 다음 배치 사이클의 큐와 뒤섞이므로 여기서 실패로 기록하고
     * 다음 배치 사이클(익일 재수집)로 이월시킨다.
     */
    private void logRetryAbandoned(RetryQueueManager.PendingRetry pending) {
        CollectRequest request = pending.request();
        RetryFailureDetail detail = pending.lastFailure();
        logFailure(request.housingType(), request.dealCategory(), request.sggCd(), request.dealYmd(),
                resolveDatasetId(request, detail), resolveResultCode(detail),
                appendRolloverNote(detail, "배치 조기 중단으로 재시도 취소 — 다음 배치 사이클로 이월"));
    }

    private String resolveDatasetId(CollectRequest request, RetryFailureDetail detail) {
        if (detail != null && detail.datasetId() != null) {
            return detail.datasetId();
        }
        return datasetRegistry.resolve(request.housingType(), request.dealCategory()).get(0).datasetId();
    }

    private String resolveResultCode(RetryFailureDetail detail) {
        return detail != null && detail.resultCode() != null ? detail.resultCode() : "N/A";
    }

    private String appendRolloverNote(RetryFailureDetail detail, String rolloverNote) {
        if (detail != null && detail.message() != null) {
            return detail.message() + " — " + rolloverNote;
        }
        return rolloverNote;
    }

    private void logStructuralFailure(HousingType housingType, DealCategory dealCategory, String sggCd,
                                       String dealYmd, String message) {
        // 서비스키 문제가 아니므로 연속 실패 카운트는 리셋한다.
        consecutiveAbortBatchCount = 0;
        String representativeDatasetId = datasetRegistry.resolve(housingType, dealCategory).get(0).datasetId();
        logFailure(housingType, dealCategory, sggCd, dealYmd, representativeDatasetId, "N/A", message);
    }

    private void handleResultCodeFailure(HousingType housingType, DealCategory dealCategory, String sggCd,
                                          String dealYmd, OpenApiResultCodeException e) {
        if (e.judgment() == ErrorCodeJudgment.ABORT_BATCH) {
            consecutiveAbortBatchCount++;
        } else {
            consecutiveAbortBatchCount = 0;
        }
        logFailure(housingType, dealCategory, sggCd, dealYmd, e.datasetId(), e.resultCode(), e.getMessage());

        if (consecutiveAbortBatchCount >= CONSECUTIVE_AUTH_FAILURE_THRESHOLD) {
            throw new CriticalBatchException(e.resultCode(), consecutiveAbortBatchCount);
        }
    }

    /**
     * ApiResponseXml은 조합 하나(APT+SALE이면 기본·상세 2개 데이터셋)의 페이지를 이어붙인 것이라,
     * batch_log의 단일 dataset_id 컬럼에 맞춰 데이터셋별로 나눠 한 행씩 기록한다. 각 데이터셋의 페이지
     * body를 TradeIngestionPipeline(BAT-PRS-01→BAT-MAT-01/02→BAT-LOD-01)에 그대로 넘겨 실제로
     * trade 테이블에 적재하고, 그 결과(LoadResult)를 processedCount/errorCount에 기록한다.
     */
    private void logSuccess(HousingType housingType, DealCategory dealCategory, String sggCd, String dealYmd,
                             ApiResponseXml response) {
        Map<String, List<String>> bodiesByDataset = response.pages().stream()
                .collect(Collectors.groupingBy(DatasetPage::datasetId, LinkedHashMap::new,
                        Collectors.mapping(DatasetPage::body, Collectors.toList())));
        bodiesByDataset.forEach(
                (datasetId, bodies) -> ingestAndLog(housingType, dealCategory, sggCd, dealYmd, datasetId, bodies));
    }

    /**
     * tradeIngestionPipeline.process()가 예상 못한 런타임 예외를 던지면(버그 등) 이 데이터셋만 실패로
     * 기록하고 다음 데이터셋·조합은 계속 진행한다 — processCombination()의 catch 목록
     * (OpenApiResultCodeException 등)은 API 호출 실패만 다루므로, 여기서 새는 예외는 그 catch를
     * 비껴가 orchestrate()의 조합 순회 전체를 멈춰버린다.
     */
    private void ingestAndLog(HousingType housingType, DealCategory dealCategory, String sggCd, String dealYmd,
                               String datasetId, List<String> bodies) {
        BatchLog batchLog = BatchLog.start(housingType, dealCategory, sggCd, dealYmd, datasetId);
        try {
            LoadResult result = tradeIngestionPipeline.process(housingType, dealCategory, datasetId, bodies);
            batchLog.finish("000", null, true, result.processedCount(), result.errorCount());
            touchedComplexIds.addAll(result.touchedComplexIds());
            touchedLegalDongCds.addAll(result.touchedLegalDongCds());
        } catch (RuntimeException e) {
            log.error("BAT-LOD-01 파이프라인 처리 실패, 이 데이터셋만 실패로 기록하고 계속 진행한다: datasetId={}", datasetId, e);
            batchLog.finish("000", truncate(e.getMessage()), false, 0, 0);
        }
        batchLogRepository.save(batchLog);
    }

    private void logFailure(HousingType housingType, DealCategory dealCategory, String sggCd, String dealYmd,
                             String datasetId, String resultCode, String resultMessage) {
        BatchLog batchLog = BatchLog.start(housingType, dealCategory, sggCd, dealYmd, datasetId);
        batchLog.finish(resultCode, truncate(resultMessage), false, 0, 1);
        batchLogRepository.save(batchLog);
    }

    private String truncate(String message) {
        if (message == null || message.length() <= RESULT_MESSAGE_MAX_LENGTH) {
            return message;
        }
        return message.substring(0, RESULT_MESSAGE_MAX_LENGTH);
    }
}
