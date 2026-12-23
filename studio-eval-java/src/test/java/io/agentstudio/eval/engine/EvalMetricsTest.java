package io.agentstudio.eval.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentstudio.eval.persistence.entity.EvalHumanReviewEntity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

class EvalMetricsTest {
    @Test
    void noReviewsLeaveBothMetricsUndefined() {
        var result = EvalMetrics.computeHumanAgreement(List.of());
        assertEquals(0, result.path("count").asInt(-1));
        assertTrue(result.path("exact_agreement").isNull());
        assertTrue(result.path("cohens_kappa").isNull());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void agreementOnOneCategoryLeavesKappaUndefined(int label) {
        var result = EvalMetrics.computeHumanAgreement(List.of(review(label, label), review(label, label)));
        assertEquals(2, result.path("count").asInt());
        assertEquals(1.0, result.path("exact_agreement").asDouble());
        assertTrue(result.path("cohens_kappa").isNull());
    }

    @Test
    void perfectAgreementAcrossBothCategoriesHasUnitKappa() {
        var result = EvalMetrics.computeHumanAgreement(List.of(review(1, 1), review(0, 0)));
        assertEquals(1.0, result.path("exact_agreement").asDouble());
        assertEquals(1.0, result.path("cohens_kappa").asDouble());
    }

    @Test
    void disagreementAdjustsForChanceBeforeRounding() {
        var result = EvalMetrics.computeHumanAgreement(List.of(review(1, 1), review(1, 0), review(0, 0)));
        assertEquals(0.6667, result.path("exact_agreement").asDouble());
        assertEquals(0.4, result.path("cohens_kappa").asDouble());
    }

    private static EvalHumanReviewEntity review(int human, int model) {
        var review = new EvalHumanReviewEntity();
        review.setPassed(human);
        review.setModelPassed(model);
        return review;
    }
}
