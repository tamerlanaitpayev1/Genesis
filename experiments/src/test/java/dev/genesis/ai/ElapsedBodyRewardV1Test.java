package dev.genesis.ai;
import dev.genesis.core.agent.WorldAgentProtocol.Needs;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ElapsedBodyRewardV1Test {
    private static Needs body(double hunger) { return new Needs(hunger, 20, 10, 100); }
    @Test void segmentingTheSameBodyStreamDoesNotChangeItsDiscountedReturn() {
        var whole = new ElapsedBodyRewardV1(body(60)); var first = new ElapsedBodyRewardV1(body(60));
        for (int i = 1; i <= 4; i++) { whole.tick(body(60 + i)); first.tick(body(60 + i)); }
        var second = new ElapsedBodyRewardV1(body(64));
        for (int i = 5; i <= 12; i++) { whole.tick(body(60 + i)); second.tick(body(60 + i)); }
        whole.effectAtCurrentTick(body(37)); second.effectAtCurrentTick(body(37));
        assertEquals(whole.reward(), first.reward() + ElapsedBodyRewardV1.discount(4) * second.reward(), 1e-12);
        assertEquals(12, whole.elapsed()); assertEquals(.5, ElapsedBodyRewardV1.discount(48_000), 0);
    }
    @Test void unchangedBodyHasNoLivingTaxAndWorkEffectDoesNotInventAnotherTick() {
        var reward = new ElapsedBodyRewardV1(body(60));
        assertThrows(IllegalStateException.class, () -> reward.effectAtCurrentTick(body(25)));
        for (int i = 0; i < 12; i++) reward.tick(body(60));
        assertEquals(0, reward.reward(), 0); reward.effectAtCurrentTick(body(25));
        assertEquals(ElapsedBodyRewardV1.discount(11) * (ElapsedBodyRewardV1.utility(body(25)) - ElapsedBodyRewardV1.utility(body(60))), reward.reward(), 1e-12);
        assertEquals(12, reward.elapsed());
    }
}
