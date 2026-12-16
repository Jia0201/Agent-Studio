package io.agentstudio.eval.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("studio_eval_human_review")
public class EvalHumanReviewEntity {
    @TableId(type = IdType.INPUT)
    private Long id;

    private String reviewId;
    private String tenantId;
    private String spaceId;
    private String experimentId;
    private String caseId;
    private Integer trialIndex;
    private String reviewer;
    private Integer passed;
    private Double score;
    private String comment;
    private Integer modelPassed;
    private Integer agreesWithModel;
    private Long createdAtMs;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getReviewId() { return reviewId; }
    public void setReviewId(String reviewId) { this.reviewId = reviewId; }

    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }

    public String getSpaceId() { return spaceId; }
    public void setSpaceId(String spaceId) { this.spaceId = spaceId; }

    public String getExperimentId() { return experimentId; }
    public void setExperimentId(String experimentId) { this.experimentId = experimentId; }

    public String getCaseId() { return caseId; }
    public void setCaseId(String caseId) { this.caseId = caseId; }

    public Integer getTrialIndex() { return trialIndex; }
    public void setTrialIndex(Integer trialIndex) { this.trialIndex = trialIndex; }

    public String getReviewer() { return reviewer; }
    public void setReviewer(String reviewer) { this.reviewer = reviewer; }

    public Integer getPassed() { return passed; }
    public void setPassed(Integer passed) { this.passed = passed; }

    public Double getScore() { return score; }
    public void setScore(Double score) { this.score = score; }

    public String getComment() { return comment; }
    public void setComment(String comment) { this.comment = comment; }

    public Integer getModelPassed() { return modelPassed; }
    public void setModelPassed(Integer modelPassed) { this.modelPassed = modelPassed; }

    public Integer getAgreesWithModel() { return agreesWithModel; }
    public void setAgreesWithModel(Integer agreesWithModel) { this.agreesWithModel = agreesWithModel; }

    public Long getCreatedAtMs() { return createdAtMs; }
    public void setCreatedAtMs(Long createdAtMs) { this.createdAtMs = createdAtMs; }
}
