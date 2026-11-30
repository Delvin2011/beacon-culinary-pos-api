package com.optimumscs.pos.portal;

import com.optimumscs.pos.common.logging.RequestLogContext;
import com.optimumscs.pos.portal.OperatorAudit.Operator;
import com.optimumscs.pos.portal.OperatorAudit.Result;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** T3-1: the operators' audit log in the suite's (throwaway) platform database. */
@SpringBootTest
class OperatorAuditIntegrationTests {
    @Autowired
    private OperatorAudit audit;
    @Autowired
    private PlatformDatabase platform;

    @BeforeEach
    void empty() {
        platform.jdbc().update("DELETE FROM operator_audit");
    }

    @Test
    void aRow_holdsWhoWhatTheResultTheReasonAndTheRequestId() {
        MDC.put(RequestLogContext.REQUEST_ID, "req-audit-0001");
        try {
            audit.record(new Operator("11111111-2222-3333-4444-555555555555", "Ann Operator", "ann@optimumscs.com"),
                    OperatorAudit.SIGN_IN, null, Result.SUCCEEDED, null);
        } finally {
            MDC.remove(RequestLogContext.REQUEST_ID);
        }

        var entry = audit.page(0, 10).items().get(0);
        assertThat(entry.operatorObjectId()).isEqualTo("11111111-2222-3333-4444-555555555555");
        assertThat(entry.operatorName()).isEqualTo("Ann Operator");
        assertThat(entry.operatorEmail()).isEqualTo("ann@optimumscs.com");
        assertThat(entry.action()).isEqualTo(OperatorAudit.SIGN_IN);
        assertThat(entry.result()).isEqualTo(Result.SUCCEEDED);
        assertThat(entry.target()).isNull();
        assertThat(entry.reason()).isNull();
        assertThat(entry.requestId()).isEqualTo("req-audit-0001");
        assertThat(Duration.between(entry.occurredAt(), Instant.now()).abs()).isLessThan(Duration.ofMinutes(1));
    }

    @Test
    void aFailedSignIn_hasNoOperator() {
        audit.record(Operator.UNKNOWN, OperatorAudit.SIGN_IN_FAILED, null, Result.FAILED, "ACCESS_DENIED");

        var entry = audit.page(0, 10).items().get(0);
        assertThat(entry.operatorObjectId()).isNull();
        assertThat(entry.operatorName()).isNull();
        assertThat(entry.operatorEmail()).isNull();
        assertThat(entry.result()).isEqualTo(Result.FAILED);
        assertThat(entry.reason()).isEqualTo("ACCESS_DENIED");
    }

    @Test
    void longValues_areCutToTheirColumn_notRefused() {
        audit.record(new Operator("x".repeat(50), "n".repeat(300), "e".repeat(400)), OperatorAudit.SIGN_IN,
                "t".repeat(200), Result.SUCCEEDED, "r".repeat(100));

        var entry = audit.page(0, 10).items().get(0);
        assertThat(entry.operatorObjectId()).hasSize(36);
        assertThat(entry.operatorName()).hasSize(256);
        assertThat(entry.operatorEmail()).hasSize(320);
        assertThat(entry.target()).hasSize(128);
        assertThat(entry.reason()).hasSize(64);
    }

    @Test
    void page_isNewestFirst_withHasMore_andRefusesSizesOver100() {
        for (var i = 1; i <= 5; i++) {
            audit.record(Operator.UNKNOWN, OperatorAudit.SIGN_IN_FAILED, "row-" + i, Result.FAILED, null);
        }

        var first = audit.page(0, 2);
        assertThat(first.items()).extracting(OperatorAudit.Entry::target).containsExactly("row-5", "row-4");
        assertThat(first.hasMore()).isTrue();
        var last = audit.page(2, 2);
        assertThat(last.items()).extracting(OperatorAudit.Entry::target).containsExactly("row-1");
        assertThat(last.hasMore()).isFalse();
        assertThat(audit.page(0, 100).items()).hasSize(5);

        for (int[] bad : new int[][]{{0, 0}, {0, 101}, {-1, 10}}) {
            assertThatThrownBy(() -> audit.page(bad[0], bad[1])).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
