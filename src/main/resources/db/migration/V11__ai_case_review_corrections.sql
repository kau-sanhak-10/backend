-- V11: 기존 검토는 어떤 수정값을 확인했는지 알 수 없으므로 정답으로 승격하지 않음.
ALTER TABLE ai_case_review
    ADD COLUMN reviewed_correction_refs TEXT NOT NULL DEFAULT '';
