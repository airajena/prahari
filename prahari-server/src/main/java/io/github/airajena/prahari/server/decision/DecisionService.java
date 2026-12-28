package io.github.airajena.prahari.server.decision;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.IdempotencyConflictException;
import io.github.airajena.prahari.server.decision.RequestMapper.InvalidRequestException;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import prahari.grpc.v1.Action;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecideResponse;
import prahari.grpc.v1.DecisionServiceGrpc;
import prahari.grpc.v1.FallbackReason;

/**
 * The decision API (05 §2). Each call runs on a virtual thread of its own, so it simply waits for the
 * engine's answer.
 */
final class DecisionService extends DecisionServiceGrpc.DecisionServiceImplBase {

    private static final Logger LOG = LoggerFactory.getLogger(DecisionService.class);

    private final DecisionEngine engine;

    DecisionService(DecisionEngine engine) {
        this.engine = engine;
    }

    @Override
    public void decide(DecideRequest request, StreamObserver<DecideResponse> caller) {
        long from = System.nanoTime();
        // A caller that gave up does not stop the decision: the attempt happened, and a retry gets this
        // answer (FM-REQ-5). Without this line, answering such a call throws.
        ((ServerCallStreamObserver<DecideResponse>) caller).setOnCancelHandler(() -> {});
        DecideResponse response;
        try {
            Decision decision = engine.decide(RequestMapper.toEngine(request));
            response = toCaller(decision, (System.nanoTime() - from) / 1_000);
        } catch (InvalidRequestException e) {
            caller.onError(
                    Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asException());
            return;
        } catch (IdempotencyConflictException e) {
            LOG.warn("idempotency_conflict: request_id {}", request.getRequestId());
            caller.onError(Status.ALREADY_EXISTS
                    .withDescription("request_id '" + request.getRequestId()
                            + "' was already used in the last 10 minutes with different request fields")
                    .asException());
            return;
        } catch (RuntimeException e) {
            LOG.error("decision_failed: request_id {}", request.getRequestId(), e);
            caller.onError(Status.INTERNAL
                    .withDescription("Prahari has a bug. Its log has the details for this request_id")
                    .asException());
            return;
        }
        caller.onNext(response);
        caller.onCompleted();
    }

    private static DecideResponse toCaller(Decision decision, long latencyMicros) {
        return DecideResponse.newBuilder()
                .setDecisionId("d-" + decision.decisionId())
                .setAction(action(decision.action()))
                .addAllReasonCodes(decision.reasons())
                .setRuleSetVersion(decision.ruleSetVersion())
                .setProfileVersion(decision.profileVersion())
                .setFallback(decision.fallback() != Fallback.NONE)
                .setFallbackReason(reason(decision.fallback()))
                .setServerLatencyMicros(latencyMicros)
                .setIdempotentReplay(decision.idempotentReplay())
                .build();
    }

    private static Action action(DecisionAction action) {
        return switch (action) {
            case ALLOW -> Action.ACTION_ALLOW;
            case CHALLENGE -> Action.ACTION_CHALLENGE;
            case REVIEW -> Action.ACTION_REVIEW;
            case BLOCK -> Action.ACTION_BLOCK;
        };
    }

    private static FallbackReason reason(Fallback fallback) {
        return switch (fallback) {
            case NONE -> FallbackReason.FALLBACK_REASON_UNSPECIFIED;
            case FALLBACK_TIMEOUT -> FallbackReason.FALLBACK_REASON_TIMEOUT;
            case FALLBACK_OVERLOAD -> FallbackReason.FALLBACK_REASON_OVERLOAD;
        };
    }
}
