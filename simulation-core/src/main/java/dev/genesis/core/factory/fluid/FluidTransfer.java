package dev.genesis.core.factory.fluid;

import java.util.Objects;

/** Plans absolute before/after values. The caller commits both sides in one durable transaction. */
public final class FluidTransfer {
    private FluidTransfer() { }

    public record Plan(FluidTank sourceBefore, FluidTank targetBefore,
                       FluidTank sourceAfter, FluidTank targetAfter, int moved) {
        public Plan {
            Objects.requireNonNull(sourceBefore, "source before");
            Objects.requireNonNull(targetBefore, "target before");
            Objects.requireNonNull(sourceAfter, "source after");
            Objects.requireNonNull(targetAfter, "target after");
            if (moved < 0 || sourceBefore.capacity() != sourceAfter.capacity()
                    || targetBefore.capacity() != targetAfter.capacity()
                    || (long) sourceBefore.amount() - sourceAfter.amount() != moved
                    || (long) targetAfter.amount() - targetBefore.amount() != moved) {
                throw new IllegalArgumentException("A fluid transfer must preserve capacity and volume");
            }
            if (moved == 0) {
                if (!sourceBefore.equals(sourceAfter) || !targetBefore.equals(targetAfter)) {
                    throw new IllegalArgumentException("An idle transfer cannot change fluid identity");
                }
            } else {
                FluidType type = sourceBefore.content().orElseThrow().type();
                if (!sourceAfter.accepts(type) || !targetBefore.accepts(type)
                        || targetAfter.content().orElseThrow().type() != type) {
                    throw new IllegalArgumentException("A transfer cannot mix or transmute fluids");
                }
            }
        }

        public boolean changed() { return moved != 0; }
    }

    /** Source and target must be different physical tanks; values alone cannot establish identity. */
    public static Plan plan(FluidTank source, FluidTank target, int maximum) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        if (maximum < 0) throw new IllegalArgumentException("Transfer limit cannot be negative");
        if (source.isEmpty() || maximum == 0 || target.remaining() == 0) return idle(source, target);
        FluidType type = source.content().orElseThrow().type();
        if (!target.accepts(type)) return idle(source, target);
        int moved = Math.min(maximum, Math.min(source.amount(), target.remaining()));
        return new Plan(source, target,
                FluidTank.of(source.capacity(), type, source.amount() - moved),
                FluidTank.of(target.capacity(), type, target.amount() + moved), moved);
    }

    private static Plan idle(FluidTank source, FluidTank target) {
        return new Plan(source, target, source, target, 0);
    }
}
