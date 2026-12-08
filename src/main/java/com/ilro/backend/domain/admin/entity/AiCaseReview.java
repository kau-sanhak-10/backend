package com.ilro.backend.domain.admin.entity;

import com.ilro.backend.domain.ai.entity.AiDecision;
import com.ilro.backend.global.entity.BaseCreatedEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

// 운영자가 AI 판단 기록 1건에 남긴 검토 결과 (O-10, BE-23) - 판단 기록마다 하나
// 품질 개선용 기록일 뿐, 문의·예약·알림과 이어지는 칸이 없음
// 저장은 한 줄로 넣거나 바꾸는 SQL로 함 (AiCaseQueries.save - 두 운영자가 동시에 저장해도 한 행만 남게)
@Getter
@Entity
@Table(name = "ai_case_review")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AiCaseReview extends BaseCreatedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "ai_decision_id", nullable = false, unique = true)
    private AiDecision aiDecision;

    // 저장되는 값은 NEEDS_REVIEW·CONFIRMED_ERROR·NOT_ERROR (행이 없으면 미검토)
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AiCaseReviewStatus reviewStatus;

    // 오류로 확정하면 필수, 오류가 아니면 비움
    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private AiErrorCategory errorCategory;

    @Enumerated(EnumType.STRING)
    @Column(length = 10)
    private AiCasePriority priority;

    // 고객 이름·전화번호·주소를 적지 않음
    @Column(length = 500)
    private String memo;

    // 마지막으로 저장한 운영자
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reviewed_by", nullable = false)
    private Admin reviewedBy;

    @Column(nullable = false)
    private Instant reviewedAt;

    // 실제로 확인한 AI 행:수정 행 식별자만 쉼표로 구분해 저장.
    @Column(nullable = false, columnDefinition = "text")
    private String reviewedCorrectionRefs;
}
