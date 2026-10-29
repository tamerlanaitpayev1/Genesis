package dev.genesis.core.factory.circuit;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import static dev.genesis.core.factory.circuit.CircuitLogic.*;
import static org.junit.jupiter.api.Assertions.*;

class CircuitLogicTest {
    private static final String A = "virtual:genesis:a", B = "virtual:genesis:b";
    @Test void summationWrapsAndCancelsWithoutDependingOnSourceOrder() {
        var first = new Signals(Map.of(A, Integer.MAX_VALUE, B, 3));
        var second = new Signals(Map.of(A, 1, B, -3));
        assertEquals(new Signals(Map.of(A, Integer.MIN_VALUE)), combine(List.of(first, second)));
        assertEquals(combine(List.of(first, second)), combine(List.of(second, first)));
        var full = new TreeMap<String, Integer>();
        for (int i = 0; i < 32; i++) full.put("virtual:genesis:s" + i, 1);
        var sources = List.of(new Signals(full), new Signals(Map.of(A, 1)), new Signals(Map.of(A, -1)));
        assertEquals(new Signals(full), combine(sources));
        assertThrows(IllegalArgumentException.class, () -> combine(sources.subList(0, 2)));
    }
    @Test void arithmeticHasBoundedExplicitIntegerSemantics() {
        assertEquals(Integer.MIN_VALUE, Operator.ADD.apply(Integer.MAX_VALUE, 1));
        assertEquals(Integer.MIN_VALUE, Operator.DIVIDE.apply(Integer.MIN_VALUE, -1));
        assertEquals(0, Operator.DIVIDE.apply(123, 0)); assertEquals(0, Operator.MODULO.apply(123, 0));
        assertEquals(-1, Operator.SHIFT_RIGHT.apply(-1, 31)); assertEquals(2, Operator.SHIFT_LEFT.apply(1, 33));
        assertEquals(0, Operator.POWER.apply(2, Integer.MAX_VALUE));
        assertEquals(1, Operator.POWER.apply(0, 0)); assertEquals(0, Operator.POWER.apply(3, -1));
        var each = new Arithmetic(Operand.channel("each"), Operator.MULTIPLY, Operand.value(2), "each");
        assertEquals(new Signals(Map.of(A, 4, B, -6)), each.evaluate(new Signals(Map.of(A, 2, B, -3))));
        var sum = new Arithmetic(Operand.channel("each"), Operator.ADD, Operand.value(0), A);
        assertEquals(new Signals(Map.of(A, -1)), sum.evaluate(new Signals(Map.of(A, 2, B, -3))));
    }
    @Test void decidersSupportEachAnyAllAndCopyWithoutMutatingInputs() {
        var input = new Signals(Map.of(A, 4, B, -2));
        var each = new Decider(new Condition(Operand.channel("each"), Comparison.GREATER, Operand.value(0)), "each", true);
        assertEquals(new Signals(Map.of(A, 4)), each.evaluate(input));
        var any = new Condition(Operand.channel("anything"), Comparison.GREATER, Operand.value(3));
        assertTrue(any.test(input)); assertFalse(any.test(Signals.empty()));
        var all = new Condition(Operand.channel("everything"), Comparison.GREATER, Operand.value(0));
        assertFalse(all.test(input)); assertTrue(all.test(Signals.empty()));
        assertEquals(new Signals(Map.of(A, 1, B, 1)), new Decider(any, "everything", false).evaluate(input));
        assertEquals(new Signals(Map.of(A, 4, B, -2)), input);
        assertThrows(UnsupportedOperationException.class, () -> input.values().put(A, 7));
    }
    @Test void feedbackUsesImmutablePreviousFrameAndNotEvaluationOrder() {
        var increment = new Arithmetic(Operand.channel(A), Operator.ADD, Operand.value(1), A);
        var doubleValue = new Arithmetic(Operand.channel(A), Operator.MULTIPLY, Operand.value(2), B);
        Signals previous = Signals.empty();
        for (int frame = 1; frame <= 20; frame++) {
            var nextA = increment.evaluate(previous); var nextB = doubleValue.evaluate(previous);
            assertEquals(combine(List.of(nextA, nextB)), combine(List.of(doubleValue.evaluate(previous), increment.evaluate(previous))));
            assertEquals(frame, nextA.get(A)); assertEquals((frame - 1) * 2, nextB.get(B));
            previous = combine(List.of(nextA, nextB));
        }
    }
    @Test void invalidNamesOversizedVectorsAndSourceFanInFailExplicitly() {
        assertThrows(IllegalArgumentException.class, () -> new Signals(Map.of("not a signal", 1)));
        assertThrows(IllegalArgumentException.class, () -> new Operand(A, 1));
        var tooMany = new ArrayList<Signals>(); for (int i = 0; i < 33; i++) tooMany.add(Signals.empty());
        assertThrows(IllegalArgumentException.class, () -> combine(tooMany));
        assertThrows(IllegalArgumentException.class, () -> new Arithmetic(Operand.channel("anything"), Operator.ADD, Operand.value(1), A));
    }
}
