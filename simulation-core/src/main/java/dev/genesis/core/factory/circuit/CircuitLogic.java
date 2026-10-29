package dev.genesis.core.factory.circuit;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Deterministic signed 32-bit signals. Arithmetic wraps modulo 2^32; zero channels are omitted. */
public final class CircuitLogic {
    public static final int MAX_SIGNALS = 32;
    public static final int MAX_SOURCES = 32;
    private CircuitLogic() { }

    public static String signal(String id) {
        if (id == null || id.length() > 160 || !id.matches("(item|fluid|energy|virtual):[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException("Invalid circuit signal: " + id);
        return id;
    }

    public record Signals(Map<String, Integer> values) {
        public Signals {
            Objects.requireNonNull(values, "values");
            if (values.size() > MAX_SIGNALS) throw new IllegalArgumentException("Circuit has more than 32 signals");
            var copy = new TreeMap<String, Integer>();
            values.forEach((key, value) -> {
                signal(key); Objects.requireNonNull(value, "value");
                if (value != 0) copy.put(key, value);
            });
            values = Collections.unmodifiableMap(copy);
        }
        public static Signals empty() { return new Signals(Map.of()); }
        public int get(String key) { return values.getOrDefault(signal(key), 0); }
    }

    /** All additions are associative modulo 2^32. Capacity is checked after cancellation, not by input order. */
    public static Signals combine(Iterable<Signals> sources) {
        var sum = new TreeMap<String, Integer>(); int count = 0;
        for (Signals source : sources) {
            if (++count > MAX_SOURCES) throw new IllegalArgumentException("More than 32 circuit sources");
            source.values.forEach((key, value) -> sum.merge(key, value, (a, b) -> a + b));
        }
        sum.values().removeIf(value -> value == 0);
        return new Signals(sum);
    }

    public record Operand(String signal, Integer constant) {
        public Operand {
            if ((signal == null) == (constant == null)) throw new IllegalArgumentException("One operand kind is required");
            if (signal != null && !wildcard(signal)) CircuitLogic.signal(signal);
        }
        public static Operand value(int value) { return new Operand(null, value); }
        public static Operand channel(String name) { return new Operand(name, null); }
        public boolean is(String name) { return name.equals(signal); }
        public int read(Signals input) {
            if (constant != null) return constant;
            if (wildcard(signal)) throw new IllegalArgumentException("Wildcard needs a vector operation");
            return input.get(signal);
        }
    }

    public enum Operator {
        ADD, SUBTRACT, MULTIPLY, DIVIDE, MODULO, POWER, SHIFT_LEFT, SHIFT_RIGHT, AND, OR, XOR;
        public int apply(int a, int b) {
            return switch (this) {
                case ADD -> a + b;
                case SUBTRACT -> a - b;
                case MULTIPLY -> a * b;
                case DIVIDE -> b == 0 ? 0 : a / b;
                case MODULO -> b == 0 ? 0 : a % b;
                case SHIFT_LEFT -> a << (b & 31);
                case SHIFT_RIGHT -> a >> (b & 31);
                case AND -> a & b;
                case OR -> a | b;
                case XOR -> a ^ b;
                case POWER -> power(a, b);
            };
        }
    }
    /** Negative powers produce zero. Exponentiation needs at most 31 iterations, including huge exponents. */
    private static int power(int value, int exponent) {
        if (exponent < 0) return 0;
        int result = 1;
        while (exponent != 0) {
            if ((exponent & 1) != 0) result *= value;
            exponent >>>= 1;
            if (exponent != 0) value *= value;
        }
        return result;
    }
    public enum Comparison {
        LESS, LESS_EQUAL, EQUAL, NOT_EQUAL, GREATER_EQUAL, GREATER;
        public boolean test(int a, int b) {
            return switch (this) {
                case LESS -> a < b; case LESS_EQUAL -> a <= b; case EQUAL -> a == b;
                case NOT_EQUAL -> a != b; case GREATER_EQUAL -> a >= b; case GREATER -> a > b;
            };
        }
    }
    public record Condition(Operand left, Comparison comparison, Operand right) {
        public Condition {
            Objects.requireNonNull(left); Objects.requireNonNull(comparison); Objects.requireNonNull(right);
            if (wildcard(right.signal)) throw new IllegalArgumentException("Right operand cannot be a wildcard");
        }
        public boolean test(Signals input) {
            int rightValue = right.read(input);
            if (left.is("anything") || left.is("each"))
                return input.values.values().stream().anyMatch(value -> comparison.test(value, rightValue));
            if (left.is("everything"))
                return input.values.values().stream().allMatch(value -> comparison.test(value, rightValue));
            return comparison.test(left.read(input), rightValue);
        }
    }
    public record Arithmetic(Operand left, Operator operator, Operand right, String output) {
        public Arithmetic {
            Objects.requireNonNull(left); Objects.requireNonNull(operator); Objects.requireNonNull(right);
            if (left.is("anything") || left.is("everything") || wildcard(right.signal))
                throw new IllegalArgumentException("Only arithmetic left operand supports each");
            if ("each".equals(output)) {
                if (!left.is("each")) throw new IllegalArgumentException("Each output needs each input");
            } else signal(output);
        }
        public Signals evaluate(Signals input) {
            var result = new TreeMap<String, Integer>(); int rightValue = right.read(input);
            if (left.is("each")) input.values.forEach((key, value) ->
                    result.merge(output.equals("each") ? key : output, operator.apply(value, rightValue), (a, b) -> a + b));
            else result.put(output, operator.apply(left.read(input), rightValue));
            return new Signals(result);
        }
    }
    public record Decider(Condition condition, String output, boolean copyInputCount) {
        public Decider {
            Objects.requireNonNull(condition);
            if (condition.left.is("each") && "everything".equals(output))
                throw new IllegalArgumentException("Each condition cannot output everything");
            if ("each".equals(output)) {
                if (!condition.left.is("each")) throw new IllegalArgumentException("Each output needs each input");
            } else if (!"everything".equals(output)) signal(output);
        }
        public Signals evaluate(Signals input) {
            var result = new TreeMap<String, Integer>();
            if (condition.left.is("each")) {
                int right = condition.right.read(input);
                for (var entry : input.values.entrySet()) if (condition.comparison.test(entry.getValue(), right)) {
                    String key = output.equals("each") ? entry.getKey() : output;
                    int amount = copyInputCount ? entry.getValue() : 1;
                    result.merge(key, amount, (a, b) -> a + b);
                }
            } else if (condition.test(input)) {
                if (output.equals("everything")) input.values.forEach((key, value) -> result.put(key, copyInputCount ? value : 1));
                else result.put(output, copyInputCount ? input.get(output) : 1);
            }
            return new Signals(result);
        }
    }
    private static boolean wildcard(String value) { return "each".equals(value) || "anything".equals(value) || "everything".equals(value); }
}
