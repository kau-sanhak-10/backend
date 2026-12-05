package com.ilro.backend.domain.admin.entity;

// 어느 단계의 오류인지 (O-10) - 정보 추출·분류·매뉴얼 검색·요약·추가 질문·사람 전달, 그 밖
public enum AiErrorCategory {
    EXTRACTION, CLASSIFICATION, MANUAL_SEARCH, SUMMARY, FOLLOW_UP_QUESTION, HANDOFF, OTHER
}
