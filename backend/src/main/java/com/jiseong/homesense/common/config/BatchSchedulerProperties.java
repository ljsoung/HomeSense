package com.jiseong.homesense.common.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import com.jiseong.homesense.trade.entity.HousingType;

import jakarta.validation.constraints.Min;

/**
 * BAT-SCH-01. homesense.batch.scheduler.* 설정을 바인딩한다.
 * housingTypes는 FR-2.2에 따라 1단계는 APT만, 2단계부터는 APT,VILLA로 코드 변경 없이
 * 이 설정값만 넓히면 되도록 만든 확장 지점이다.
 *
 * <p>{@code saleRecollectMonths}: 정기 런이 매매를 다시 받는 계약월 수(당월 포함, 기본 6). 매매 원천의 등기일·해제 여부는
 * 계약 후 몇 달에 걸쳐 채워지므로 그동안 다시 받아 upsert로 갱신한다(CLAUDE.md "BAT-SCH-01 매매 재수집 범위" 절). 전월세는
 * 원천에 등기·해제가 없어 신고 기한(30일)을 덮는 2개월만 받는다. 2보다 작게 두면 매매 지연 신고분을 놓치므로 막는다.
 */
@ConfigurationProperties(prefix = "homesense.batch.scheduler")
@Validated
public record BatchSchedulerProperties(
        List<HousingType> housingTypes,
        @DefaultValue("6") @Min(2) int saleRecollectMonths) {
}
