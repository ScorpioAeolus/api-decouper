package com.api.decouper.examples.game;

import com.api.decouper.api.*;
import com.api.decouper.spi.TaskHandler;
import com.infeed.spi.annotation.BizSpi;
import java.time.Instant;

/** Read-only channel operation. No path in this handler initiates a payment. */
@BizSpi(name = "GAME_PAYMENT_QUERY:v1")
public final class GamePaymentQueryHandler implements TaskHandler<RechargeRequest, ChannelPayment> {
  private final GameRechargeService game;
  private final PaymentChannelClient channel;
  private final TaskCodec<RechargeRequest, ChannelPayment> codec;

  public GamePaymentQueryHandler(GameRechargeService game, PaymentChannelClient channel,
      TaskCodec<RechargeRequest, ChannelPayment> codec) {
    this.game = game;
    this.channel = channel;
    this.codec = codec;
  }

  public TaskCodec<RechargeRequest, ChannelPayment> codec() {
    return codec;
  }

  public ExecutionResult<ChannelPayment> execute(TaskContext context, RechargeRequest request)
      throws Exception {
    ChannelPayment reply = query(context, request);
    if ("PAID".equals(reply.state)) return ExecutionResult.success(reply);
    return ExecutionResult.unknown("PAYMENT_NOT_CONFIRMED");
  }

  public RecoveryDecision<ChannelPayment> recover(TaskContext context, RechargeRequest request)
      throws Exception {
    ChannelPayment reply = query(context, request);
    if ("PAID".equals(reply.state))
      return RecoveryDecision.confirmed(ExecutionResult.success(reply));
    if ("ACCEPTED".equals(reply.state))
      return RecoveryDecision.waitUntil(Instant.now().plusSeconds(5), "WAIT_FOR_PAYMENT");
    return RecoveryDecision.manual("CHANNEL_STATE_CONFLICT");
  }

  private ChannelPayment query(TaskContext context, RechargeRequest request) throws Exception {
    if (!context.getBizId().equals(request.orderId)) throw new IllegalArgumentException("Order mismatch");
    ChannelPayment reply = channel.query(request.orderId);
    GameRechargeService.verify(request, reply);
    return reply;
  }

  public void applyResult(TaskContext context, RechargeRequest request,
      ExecutionResult<ChannelPayment> result) {
    if (!context.getBizId().equals(request.orderId) || result.getKind() != ExecutionResult.Kind.SUCCESS
        || !"PAID".equals(result.getValue().state))
      throw new IllegalStateException("Unconfirmed payment");
    game.applyInitiation(request, result.getValue(), true);
  }
}
