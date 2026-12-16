package io.agentstudio.eval.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("studio_eval_experiment")
public class EvalExperimentEntity {
    @TableId(type = IdType.INPUT)
    private Long id;

    private String experimentId;
    private String tenantId;
    private String spaceId;
    private String userId;
    private String applicationId;
    private String suiteId;
    private String suiteVersionId;
    private String candidateVersionId;
    private String baselineVersionId;
    private Integer trials;
    private String status;
    private String releaseGate;
    private Double passRate;
    private Double passAtK;
    private Double passPowerK;
    private Double avgScore;
    private Long bodyRootId;
    private Long createdAtMs;
    private Long completedAtMs;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getExperimentId() {
        return experimentId;
    }

    public void setExperimentId(String experimentId) {
        this.experimentId = experimentId;
    }

    public String getTenantId() {
        return tenantId;
    }

    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public String getSpaceId() {
        return spaceId;
    }

    public void setSpaceId(String spaceId) {
        this.spaceId = spaceId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getApplicationId() {
        return applicationId;
    }

    public void setApplicationId(String applicationId) {
        this.applicationId = applicationId;
    }

    public String getSuiteId() {
        return suiteId;
    }

    public void setSuiteId(String suiteId) {
        this.suiteId = suiteId;
    }

    public String getSuiteVersionId() {
        return suiteVersionId;
    }

    public void setSuiteVersionId(String suiteVersionId) {
        this.suiteVersionId = suiteVersionId;
    }

    public String getCandidateVersionId() {
        return candidateVersionId;
    }

    public void setCandidateVersionId(String candidateVersionId) {
        this.candidateVersionId = candidateVersionId;
    }

    public String getBaselineVersionId() {
        return baselineVersionId;
    }

    public void setBaselineVersionId(String baselineVersionId) {
        this.baselineVersionId = baselineVersionId;
    }

    public Integer getTrials() {
        return trials;
    }

    public void setTrials(Integer trials) {
        this.trials = trials;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getReleaseGate() {
        return releaseGate;
    }

    public void setReleaseGate(String releaseGate) {
        this.releaseGate = releaseGate;
    }

    public Double getPassRate() {
        return passRate;
    }

    public void setPassRate(Double passRate) {
        this.passRate = passRate;
    }

    public Double getPassAtK() {
        return passAtK;
    }

    public void setPassAtK(Double passAtK) {
        this.passAtK = passAtK;
    }

    public Double getPassPowerK() {
        return passPowerK;
    }

    public void setPassPowerK(Double passPowerK) {
        this.passPowerK = passPowerK;
    }

    public Double getAvgScore() {
        return avgScore;
    }

    public void setAvgScore(Double avgScore) {
        this.avgScore = avgScore;
    }

    public Long getBodyRootId() {
        return bodyRootId;
    }

    public void setBodyRootId(Long bodyRootId) {
        this.bodyRootId = bodyRootId;
    }

    public Long getCreatedAtMs() {
        return createdAtMs;
    }

    public void setCreatedAtMs(Long createdAtMs) {
        this.createdAtMs = createdAtMs;
    }

    public Long getCompletedAtMs() {
        return completedAtMs;
    }

    public void setCompletedAtMs(Long completedAtMs) {
        this.completedAtMs = completedAtMs;
    }
}
