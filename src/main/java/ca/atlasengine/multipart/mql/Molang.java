package ca.atlasengine.multipart.mql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Predicate;

/**
 * A small, dependency-free Molang evaluator for Blockbench keyframe expressions.
 *
 * <p>Replaces the JIT-based {@code dev.hollowcube:mql}, whose runtime class generation reflectively calls
 * {@code ClassLoader.defineClass} — blocked by strong encapsulation on Java 16+, so it throws
 * {@code InaccessibleObjectException} on WSEE's Java 25 target and Molang keyframes never worked.
 *
 * <p>Grammar (case-insensitive; trig in DEGREES, per Bedrock): numbers, {@code + - * /} and unary {@code -},
 * parentheses, comparisons {@code < > <= >= == !=}, logical {@code && || !}, null-coalescing {@code ??},
 * ternary {@code a ? b : c} (and 2-branch {@code a ? b}), statement sequences with {@code ;}, {@code return},
 * blocks {@code { ... }}, {@code loop(count, { ... })} with {@code break}/{@code continue}, assignments to
 * {@code variable.*}/{@code v.*} and {@code temp.*}/{@code t.*}, {@code query.*}/{@code q.*} (anim_time,
 * life_time, delta_time, time, plus custom runtime queries), and the full Bedrock {@code math.*} library
 * including {@code math.lerprotate}, {@code math.hermite_blend}, and all 30 {@code math.ease_*} functions.
 * Unknown identifiers evaluate to 0. Compiled expressions are pure and reusable.
 */
final class Molang {

    static MQLEvaluator compile(String source) {
        if (source == null || source.isBlank()) return env -> 0;
        try {
            return new Parser(source.toLowerCase(Locale.ROOT)).parseProgram();
        } catch (RuntimeException parseError) {
            return env -> 0; // graceful: a malformed expression contributes 0 rather than crashing the model
        }
    }

    static MQLEvaluator compileFloat(String source) {
        if (source == null || source.isBlank()) return env -> 0;
        return new Parser(source.toLowerCase(Locale.ROOT), true).parseProgram();
    }

    private Molang() {
    }

    private static final class ReturnSignal extends RuntimeException {
        final double value;
        ReturnSignal(double value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    private static final class BreakSignal extends RuntimeException {
        static final BreakSignal INSTANCE = new BreakSignal();
        private BreakSignal() { super(null, null, false, false); }
    }

    private static final class ContinueSignal extends RuntimeException {
        static final ContinueSignal INSTANCE = new ContinueSignal();
        private ContinueSignal() { super(null, null, false, false); }
    }

    private record Expr(MQLEvaluator eval, Predicate<MQLData> defined) {
        static Expr always(MQLEvaluator eval) {
            return new Expr(eval, null);
        }

        boolean isDefined(MQLData env) {
            return defined == null || defined.test(env);
        }
    }

    private static final class Parser {
        private static final int MAX_DEPTH = 128;
        private static final int MAX_LOOP_ITERATIONS = 1024;
        private final String s;
        private int i = 0;
        private int depth = 0;
        private final boolean floatMode;

        Parser(String s) {
            this(s, false);
        }

        Parser(String s, boolean floatMode) {
            this.s = s;
            this.floatMode = floatMode;
        }

        private double rounded(double value) { return floatMode ? (double) (float) value : value; }
        private MQLEvaluator rounded(MQLEvaluator value) { return floatMode ? env -> (float) value.evaluate(env) : value; }

        private void enter() {
            if (++depth > MAX_DEPTH) throw new RuntimeException("Molang expression nesting limit exceeded");
        }

        private void leave() {
            depth--;
        }

        MQLEvaluator parseProgram() {
            List<MQLEvaluator> stmts = parseStatementList('\0');
            if (i != s.length()) {
                throw new RuntimeException("unexpected trailing token at " + i);
            }
            if (stmts.isEmpty()) return env -> 0;
            if (stmts.size() == 1) {
                MQLEvaluator single = stmts.get(0);
                return env -> {
                    try {
                        return single.evaluate(env);
                    } catch (ReturnSignal r) {
                        return r.value;
                    } catch (BreakSignal | ContinueSignal ignored) {
                        return 0;
                    }
                };
            }
            MQLEvaluator[] arr = stmts.toArray(new MQLEvaluator[0]);
            return env -> {
                double last = 0;
                try {
                    for (MQLEvaluator stmt : arr) {
                        last = stmt.evaluate(env);
                    }
                } catch (ReturnSignal r) {
                    return r.value;
                } catch (BreakSignal | ContinueSignal ignored) {
                    return last;
                }
                return last;
            };
        }

        private List<MQLEvaluator> parseStatementList(char terminator) {
            List<MQLEvaluator> stmts = new ArrayList<>();
            skipWs();
            while (i < s.length() && s.charAt(i) != terminator) {
                if (s.charAt(i) == ';') {
                    i++;
                    skipWs();
                    continue;
                }
                stmts.add(statement());
                skipWs();
                if (i < s.length() && s.charAt(i) == ';') {
                    i++;
                    skipWs();
                } else {
                    break;
                }
            }
            return stmts;
        }

        private MQLEvaluator statement() {
            enter();
            try {
                skipWs();
                if (matchKeyword("return")) {
                    MQLEvaluator val = assignment().eval();
                    return env -> {
                        throw new ReturnSignal(val.evaluate(env));
                    };
                }
                if (matchKeyword("break")) {
                    return env -> { throw BreakSignal.INSTANCE; };
                }
                if (matchKeyword("continue")) {
                    return env -> { throw ContinueSignal.INSTANCE; };
                }
                if (peek() == '{') {
                    return block();
                }
                return assignment().eval();
            } finally {
                leave();
            }
        }

        private MQLEvaluator block() {
            expect('{');
            List<MQLEvaluator> stmts = parseStatementList('}');
            expect('}');
            if (stmts.isEmpty()) return env -> 0;
            if (stmts.size() == 1) return stmts.get(0);
            MQLEvaluator[] arr = stmts.toArray(new MQLEvaluator[0]);
            return env -> {
                double last = 0;
                for (MQLEvaluator stmt : arr) {
                    last = stmt.evaluate(env);
                }
                return last;
            };
        }

        private Expr assignment() {
            enter();
            try {
                skipWs();
                int save = i;
                if (isIdentStart(peek())) {
                    int start = i;
                    while (i < s.length() && (isIdentPart(s.charAt(i)) || s.charAt(i) == '.')) i++;
                    String name = s.substring(start, i);
                    skipWs();
                    // Single '=' (not '==')
                    if (i < s.length() && s.charAt(i) == '=' && (i + 1 >= s.length() || s.charAt(i + 1) != '=')) {
                        String varName = extractVariableName(name);
                        String tempName = extractTempName(name);
                        if (varName != null || tempName != null) {
                            i++; // consume '='
                            Expr rhs = assignment();
                            MQLEvaluator rhsEval = rhs.eval();
                            if (varName != null) {
                                return Expr.always(env -> {
                                    double v = rounded(rhsEval.evaluate(env));
                                    env.setVariable(varName, v);
                                    return v;
                                });
                            } else {
                                return Expr.always(env -> {
                                    double v = rounded(rhsEval.evaluate(env));
                                    env.setTemp(tempName, v);
                                    return v;
                                });
                            }
                        }
                    }
                    i = save;
                }
                return ternary();
            } finally {
                leave();
            }
        }

        private Expr ternary() {
            enter();
            try {
                Expr cond = nullCoalesce();
                skipWs();
                // Single '?' (not '??')
                if (peek() == '?' && (i + 1 >= s.length() || s.charAt(i + 1) != '?')) {
                    i++; // consume '?'
                    MQLEvaluator a = statement();
                    skipWs();
                    if (match(':')) {
                        MQLEvaluator b = statement();
                        MQLEvaluator c = cond.eval();
                        return Expr.always(env -> c.evaluate(env) != 0 ? a.evaluate(env) : b.evaluate(env));
                    }
                    MQLEvaluator c = cond.eval();
                    return Expr.always(env -> c.evaluate(env) != 0 ? a.evaluate(env) : 0);
                }
                return cond;
            } finally {
                leave();
            }
        }

        private Expr nullCoalesce() {
            Expr left = or();
            while (true) {
                skipWs();
                if (match2('?', '?')) {
                    Expr l = left;
                    Expr r = or();
                    MQLEvaluator lEval = l.eval();
                    MQLEvaluator rEval = r.eval();
                    Predicate<MQLData> defined = (l.defined() == null || r.defined() == null)
                            ? null
                            : env -> l.isDefined(env) || r.isDefined(env);
                    left = new Expr(env -> l.isDefined(env) ? lEval.evaluate(env) : rEval.evaluate(env), defined);
                } else {
                    return left;
                }
            }
        }

        private Expr or() {
            Expr left = and();
            while (true) {
                skipWs();
                if (match2('|', '|')) {
                    MQLEvaluator l = left.eval(), r = and().eval();
                    left = Expr.always(env -> (l.evaluate(env) != 0 || r.evaluate(env) != 0) ? 1 : 0);
                } else return left;
            }
        }

        private Expr and() {
            Expr left = comparison();
            while (true) {
                skipWs();
                if (match2('&', '&')) {
                    MQLEvaluator l = left.eval(), r = comparison().eval();
                    left = Expr.always(env -> (l.evaluate(env) != 0 && r.evaluate(env) != 0) ? 1 : 0);
                } else return left;
            }
        }

        private Expr comparison() {
            Expr left = additive();
            while (true) {
                skipWs();
                if (match2('=', '=')) { MQLEvaluator l = left.eval(), r = additive().eval(); left = Expr.always(env -> l.evaluate(env) == r.evaluate(env) ? 1 : 0); }
                else if (match2('!', '=')) { MQLEvaluator l = left.eval(), r = additive().eval(); left = Expr.always(env -> l.evaluate(env) != r.evaluate(env) ? 1 : 0); }
                else if (match2('<', '=')) { MQLEvaluator l = left.eval(), r = additive().eval(); left = Expr.always(env -> l.evaluate(env) <= r.evaluate(env) ? 1 : 0); }
                else if (match2('>', '=')) { MQLEvaluator l = left.eval(), r = additive().eval(); left = Expr.always(env -> l.evaluate(env) >= r.evaluate(env) ? 1 : 0); }
                else if (match('<')) { MQLEvaluator l = left.eval(), r = additive().eval(); left = Expr.always(env -> l.evaluate(env) < r.evaluate(env) ? 1 : 0); }
                else if (match('>')) { MQLEvaluator l = left.eval(), r = additive().eval(); left = Expr.always(env -> l.evaluate(env) > r.evaluate(env) ? 1 : 0); }
                else return left;
            }
        }

        private Expr additive() {
            Expr left = multiplicative();
            while (true) {
                skipWs();
                if (match('+')) { MQLEvaluator l = left.eval(), r = multiplicative().eval(); left = Expr.always(env -> rounded(l.evaluate(env) + r.evaluate(env))); }
                else if (match('-')) { MQLEvaluator l = left.eval(), r = multiplicative().eval(); left = Expr.always(env -> rounded(l.evaluate(env) - r.evaluate(env))); }
                else return left;
            }
        }

        private Expr multiplicative() {
            Expr left = unary();
            while (true) {
                skipWs();
                if (match('*')) { MQLEvaluator l = left.eval(), r = unary().eval(); left = Expr.always(env -> rounded(l.evaluate(env) * r.evaluate(env))); }
                else if (match('/')) { MQLEvaluator l = left.eval(), r = unary().eval(); left = Expr.always(env -> { double d = r.evaluate(env); return d == 0 ? 0 : rounded(l.evaluate(env) / d); }); }
                else return left;
            }
        }

        private Expr unary() {
            enter();
            try {
                skipWs();
                if (match('+')) return unary();
                if (match('-')) { MQLEvaluator e = unary().eval(); return Expr.always(env -> -e.evaluate(env)); }
                if (match('!')) { MQLEvaluator e = unary().eval(); return Expr.always(env -> e.evaluate(env) == 0 ? 1 : 0); }
                return primary();
            } finally {
                leave();
            }
        }

        private Expr primary() {
            skipWs();
            char c = peek();
            if (c == '(') {
                i++;
                Expr e = assignment();
                skipWs();
                expect(')');
                return e;
            }
            if (c == '{') {
                return Expr.always(block());
            }
            if (isDigit(c) || c == '.') return Expr.always(number());
            if (isIdentStart(c)) return identifier();
            throw new RuntimeException("unexpected '" + c + "' at " + i);
        }

        private MQLEvaluator number() {
            int start = i;
            while (i < s.length() && (isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                int expStart = i;
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                int digitsStart = i;
                while (i < s.length() && isDigit(s.charAt(i))) i++;
                if (i == digitsStart) i = expStart; // not a valid exponent
            }
            double value = rounded(Double.parseDouble(s.substring(start, i)));
            return env -> value;
        }

        private Expr identifier() {
            int start = i;
            while (i < s.length() && (isIdentPart(s.charAt(i)) || s.charAt(i) == '.')) i++;
            String name = s.substring(start, i);
            skipWs();
            if (name.equals("loop") && peek() == '(') {
                i++; // '('
                MQLEvaluator countExpr = assignment().eval();
                skipWs();
                expect(',');
                skipWs();
                MQLEvaluator body = peek() == '{' ? block() : statement();
                skipWs();
                expect(')');
                return Expr.always(env -> {
                    int n = Math.min(MAX_LOOP_ITERATIONS, Math.max(0, (int) countExpr.evaluate(env)));
                    double last = 0;
                    for (int iter = 0; iter < n; iter++) {
                        try {
                            last = body.evaluate(env);
                        } catch (ContinueSignal ignored) {
                            // next iteration
                        } catch (BreakSignal ignored) {
                            break;
                        }
                    }
                    return last;
                });
            }
            if (peek() == '(') {
                i++;
                List<MQLEvaluator> args = new ArrayList<>();
                skipWs();
                if (peek() != ')') {
                    args.add(assignment().eval());
                    skipWs();
                    while (match(',')) { args.add(assignment().eval()); skipWs(); }
                }
                expect(')');
                if (floatMode && (name.equals("math.sin") || name.equals("math.cos"))) {
                    requireArgs(name, args, 1);
                    MQLEvaluator arg = args.get(0);
                    boolean isSin = name.equals("math.sin");
                    return Expr.always(env -> {
                        float radians = (float) arg.evaluate(env) * (float) (Math.PI / 180);
                        return (float) (isSin ? Math.sin(radians) : Math.cos(radians));
                    });
                }
                return Expr.always(rounded(function(name, args)));
            }
            return variable(name);
        }

        private static void requireArgs(String name, List<MQLEvaluator> args, int expected) {
            if (args.size() < expected) {
                throw new RuntimeException(name + " requires at least " + expected + " argument(s), got " + args.size());
            }
        }

        private static String extractVariableName(String name) {
            if (name.startsWith("variable.") && name.length() > 9) return name.substring(9);
            if (name.startsWith("v.") && name.length() > 2) return name.substring(2);
            return null;
        }

        private static String extractTempName(String name) {
            if (name.startsWith("temp.") && name.length() > 5) return name.substring(5);
            if (name.startsWith("t.") && name.length() > 2) return name.substring(2);
            return null;
        }

        private Expr variable(String name) {
            switch (name) {
                case "query.anim_time", "q.anim_time", "query.time", "q.time" -> {
                    return Expr.always(rounded(env -> env.anim_time()));
                }
                case "query.life_time", "q.life_time" -> {
                    return Expr.always(rounded(env -> env.life_time()));
                }
                case "query.delta_time", "q.delta_time" -> {
                    return Expr.always(rounded(env -> env.delta_time()));
                }
                case "math.pi" -> {
                    return Expr.always(rounded(env -> Math.PI));
                }
                case "true" -> {
                    return Expr.always(env -> 1);
                }
                case "false" -> {
                    return Expr.always(env -> 0);
                }
                default -> {
                    String varName = extractVariableName(name);
                    if (varName != null) {
                        return new Expr(rounded(env -> env.getVariable(varName)), env -> env.hasVariable(varName));
                    }
                    String tempName = extractTempName(name);
                    if (tempName != null) {
                        return new Expr(rounded(env -> env.getTemp(tempName)), env -> env.hasTemp(tempName));
                    }
                    if (name.startsWith("query.") && name.length() > 6) {
                        String q = name.substring(6);
                        return new Expr(rounded(env -> env.query(q)), env -> env.hasQuery(q));
                    }
                    if (name.startsWith("q.") && name.length() > 2) {
                        String q = name.substring(2);
                        return new Expr(rounded(env -> env.query(q)), env -> env.hasQuery(q));
                    }
                    if (name.startsWith("context.") && name.length() > 8) {
                        String q = name.substring(8);
                        return new Expr(rounded(env -> env.query(q)), env -> env.hasQuery(q));
                    }
                    if (name.startsWith("c.") && name.length() > 2) {
                        String q = name.substring(2);
                        return new Expr(rounded(env -> env.query(q)), env -> env.hasQuery(q));
                    }
                    return new Expr(env -> 0, env -> false);
                }
            }
        }

        private static MQLEvaluator ease(String name, List<MQLEvaluator> a, DoubleUnaryOperator fn) {
            if (a.size() >= 3) {
                MQLEvaluator a0 = a.get(0), a1 = a.get(1), a2 = a.get(2);
                return env -> {
                    double start = a0.evaluate(env);
                    double end = a1.evaluate(env);
                    double t = Math.max(0.0, Math.min(1.0, a2.evaluate(env)));
                    return start + (end - start) * fn.applyAsDouble(t);
                };
            }
            requireArgs(name, a, 1);
            MQLEvaluator a0 = a.get(0);
            return env -> fn.applyAsDouble(Math.max(0.0, Math.min(1.0, a0.evaluate(env))));
        }

        private static MQLEvaluator function(String name, List<MQLEvaluator> a) {
            return switch (name) {
                case "math.sin" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.sin(Math.toRadians(a0.evaluate(env))); }
                case "math.cos" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.cos(Math.toRadians(a0.evaluate(env))); }
                case "math.tan" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.tan(Math.toRadians(a0.evaluate(env))); }
                case "math.asin" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.toDegrees(Math.asin(a0.evaluate(env))); }
                case "math.acos" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.toDegrees(Math.acos(a0.evaluate(env))); }
                case "math.atan" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.toDegrees(Math.atan(a0.evaluate(env))); }
                case "math.atan2" -> { requireArgs(name, a, 2); MQLEvaluator a0 = a.get(0), a1 = a.get(1); yield env -> Math.toDegrees(Math.atan2(a0.evaluate(env), a1.evaluate(env))); }
                case "math.abs" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.abs(a0.evaluate(env)); }
                case "math.sqrt" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.sqrt(a0.evaluate(env)); }
                case "math.pow" -> { requireArgs(name, a, 2); MQLEvaluator a0 = a.get(0), a1 = a.get(1); yield env -> Math.pow(a0.evaluate(env), a1.evaluate(env)); }
                case "math.exp" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.exp(a0.evaluate(env)); }
                case "math.ln" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.log(a0.evaluate(env)); }
                case "math.mod" -> { requireArgs(name, a, 2); MQLEvaluator a0 = a.get(0), a1 = a.get(1); yield env -> { double d = a1.evaluate(env); return d == 0 ? 0 : a0.evaluate(env) % d; }; }
                case "math.min" -> { requireArgs(name, a, 2); MQLEvaluator a0 = a.get(0), a1 = a.get(1); yield env -> Math.min(a0.evaluate(env), a1.evaluate(env)); }
                case "math.max" -> { requireArgs(name, a, 2); MQLEvaluator a0 = a.get(0), a1 = a.get(1); yield env -> Math.max(a0.evaluate(env), a1.evaluate(env)); }
                case "math.floor" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.floor(a0.evaluate(env)); }
                case "math.ceil" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.ceil(a0.evaluate(env)); }
                case "math.round" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.round(a0.evaluate(env)); }
                case "math.trunc" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> (double) (long) a0.evaluate(env); }
                case "math.sign" -> { requireArgs(name, a, 1); MQLEvaluator a0 = a.get(0); yield env -> Math.signum(a0.evaluate(env)); }
                case "math.clamp" -> { requireArgs(name, a, 3); MQLEvaluator a0 = a.get(0), a1 = a.get(1), a2 = a.get(2); yield env -> Math.max(a1.evaluate(env), Math.min(a2.evaluate(env), a0.evaluate(env))); }
                case "math.lerp" -> { requireArgs(name, a, 3); MQLEvaluator a0 = a.get(0), a1 = a.get(1), a2 = a.get(2); yield env -> { double x = a0.evaluate(env), y = a1.evaluate(env), t = a2.evaluate(env); return x + (y - x) * t; }; }
                case "math.lerprotate" -> {
                    requireArgs(name, a, 3);
                    MQLEvaluator a0 = a.get(0), a1 = a.get(1), a2 = a.get(2);
                    yield env -> {
                        double start = a0.evaluate(env);
                        double end = a1.evaluate(env);
                        double t = a2.evaluate(env);
                        double diff = ((end - start) % 360.0 + 540.0) % 360.0 - 180.0;
                        return start + diff * t;
                    };
                }
                case "math.hermite_blend" -> {
                    requireArgs(name, a, 1);
                    MQLEvaluator a0 = a.get(0);
                    yield env -> {
                        double t = a0.evaluate(env);
                        return 3.0 * t * t - 2.0 * t * t * t;
                    };
                }
                case "math.random" -> { requireArgs(name, a, 2); MQLEvaluator a0 = a.get(0), a1 = a.get(1); yield env -> { double lo = a0.evaluate(env), hi = a1.evaluate(env); return lo + ThreadLocalRandom.current().nextDouble() * (hi - lo); }; }
                case "math.random_integer" -> {
                    requireArgs(name, a, 2);
                    MQLEvaluator a0 = a.get(0), a1 = a.get(1);
                    yield env -> {
                        int lo = (int) Math.floor(a0.evaluate(env));
                        int hi = (int) Math.floor(a1.evaluate(env));
                        if (hi <= lo) return lo;
                        return ThreadLocalRandom.current().nextInt(lo, hi + 1);
                    };
                }
                case "math.die_roll" -> {
                    requireArgs(name, a, 3);
                    MQLEvaluator a0 = a.get(0), a1 = a.get(1), a2 = a.get(2);
                    yield env -> {
                        int num = Math.min(MAX_LOOP_ITERATIONS, Math.max(0, (int) a0.evaluate(env)));
                        double lo = a1.evaluate(env), hi = a2.evaluate(env);
                        double sum = 0;
                        for (int k = 0; k < num; k++) sum += lo + ThreadLocalRandom.current().nextDouble() * (hi - lo);
                        return sum;
                    };
                }
                case "math.die_roll_integer" -> {
                    requireArgs(name, a, 3);
                    MQLEvaluator a0 = a.get(0), a1 = a.get(1), a2 = a.get(2);
                    yield env -> {
                        int num = Math.min(MAX_LOOP_ITERATIONS, Math.max(0, (int) a0.evaluate(env)));
                        int lo = (int) Math.floor(a1.evaluate(env)), hi = (int) Math.floor(a2.evaluate(env));
                        int sum = 0;
                        for (int k = 0; k < num; k++) sum += hi <= lo ? lo : ThreadLocalRandom.current().nextInt(lo, hi + 1);
                        return sum;
                    };
                }
                // All 30 Bedrock Molang easing functions
                case "math.ease_in_quad" -> ease(name, a, t -> t * t);
                case "math.ease_out_quad" -> ease(name, a, t -> 1.0 - (1.0 - t) * (1.0 - t));
                case "math.ease_in_out_quad" -> ease(name, a, t -> t < 0.5 ? 2.0 * t * t : 1.0 - Math.pow(-2.0 * t + 2.0, 2) / 2.0);

                case "math.ease_in_cubic" -> ease(name, a, t -> t * t * t);
                case "math.ease_out_cubic" -> ease(name, a, t -> 1.0 - Math.pow(1.0 - t, 3));
                case "math.ease_in_out_cubic" -> ease(name, a, t -> t < 0.5 ? 4.0 * t * t * t : 1.0 - Math.pow(-2.0 * t + 2.0, 3) / 2.0);

                case "math.ease_in_quart" -> ease(name, a, t -> t * t * t * t);
                case "math.ease_out_quart" -> ease(name, a, t -> 1.0 - Math.pow(1.0 - t, 4));
                case "math.ease_in_out_quart" -> ease(name, a, t -> t < 0.5 ? 8.0 * t * t * t * t : 1.0 - Math.pow(-2.0 * t + 2.0, 4) / 2.0);

                case "math.ease_in_quint" -> ease(name, a, t -> t * t * t * t * t);
                case "math.ease_out_quint" -> ease(name, a, t -> 1.0 - Math.pow(1.0 - t, 5));
                case "math.ease_in_out_quint" -> ease(name, a, t -> t < 0.5 ? 16.0 * t * t * t * t * t : 1.0 - Math.pow(-2.0 * t + 2.0, 5) / 2.0);

                case "math.ease_in_sine" -> ease(name, a, t -> 1.0 - Math.cos(t * Math.PI / 2.0));
                case "math.ease_out_sine" -> ease(name, a, t -> Math.sin(t * Math.PI / 2.0));
                case "math.ease_in_out_sine" -> ease(name, a, t -> -(Math.cos(Math.PI * t) - 1.0) / 2.0);

                case "math.ease_in_expo" -> ease(name, a, t -> t == 0.0 ? 0.0 : Math.pow(2.0, 10.0 * t - 10.0));
                case "math.ease_out_expo" -> ease(name, a, t -> t == 1.0 ? 1.0 : 1.0 - Math.pow(2.0, -10.0 * t));
                case "math.ease_in_out_expo" -> ease(name, a, t -> t == 0.0 ? 0.0 : t == 1.0 ? 1.0
                        : t < 0.5 ? Math.pow(2.0, 20.0 * t - 10.0) / 2.0
                        : (2.0 - Math.pow(2.0, -20.0 * t + 10.0)) / 2.0);

                case "math.ease_in_circ" -> ease(name, a, t -> 1.0 - Math.sqrt(Math.max(0.0, 1.0 - t * t)));
                case "math.ease_out_circ" -> ease(name, a, t -> Math.sqrt(Math.max(0.0, 1.0 - (t - 1.0) * (t - 1.0))));
                case "math.ease_in_out_circ" -> ease(name, a, t -> t < 0.5
                        ? (1.0 - Math.sqrt(Math.max(0.0, 1.0 - (2.0 * t) * (2.0 * t)))) / 2.0
                        : (Math.sqrt(Math.max(0.0, 1.0 - (-2.0 * t + 2.0) * (-2.0 * t + 2.0))) + 1.0) / 2.0);

                case "math.ease_in_bounce" -> ease(name, a, t -> 1.0 - easeOutBounce(1.0 - t));
                case "math.ease_out_bounce" -> ease(name, a, Parser::easeOutBounce);
                case "math.ease_in_out_bounce" -> ease(name, a, t -> t < 0.5
                        ? (1.0 - easeOutBounce(1.0 - 2.0 * t)) / 2.0
                        : (1.0 + easeOutBounce(2.0 * t - 1.0)) / 2.0);

                case "math.ease_in_back" -> ease(name, a, t -> {
                    final double c1 = 1.70158, c3 = c1 + 1.0;
                    return c3 * t * t * t - c1 * t * t;
                });
                case "math.ease_out_back" -> ease(name, a, t -> {
                    final double c1 = 1.70158, c3 = c1 + 1.0;
                    double u = t - 1.0;
                    return 1.0 + c3 * u * u * u + c1 * u * u;
                });
                case "math.ease_in_out_back" -> ease(name, a, t -> {
                    final double c1 = 1.70158, c2 = c1 * 1.525;
                    if (t < 0.5) {
                        double u = 2.0 * t;
                        return (u * u * ((c2 + 1.0) * u - c2)) / 2.0;
                    }
                    double u = 2.0 * t - 2.0;
                    return (u * u * ((c2 + 1.0) * u + c2) + 2.0) / 2.0;
                });

                case "math.ease_in_elastic" -> ease(name, a, t -> {
                    if (t == 0.0) return 0.0;
                    if (t == 1.0) return 1.0;
                    final double c4 = (2.0 * Math.PI) / 3.0;
                    return -Math.pow(2.0, 10.0 * t - 10.0) * Math.sin((t * 10.0 - 10.75) * c4);
                });
                case "math.ease_out_elastic" -> ease(name, a, t -> {
                    if (t == 0.0) return 0.0;
                    if (t == 1.0) return 1.0;
                    final double c4 = (2.0 * Math.PI) / 3.0;
                    return Math.pow(2.0, -10.0 * t) * Math.sin((t * 10.0 - 0.75) * c4) + 1.0;
                });
                case "math.ease_in_out_elastic" -> ease(name, a, t -> {
                    if (t == 0.0) return 0.0;
                    if (t == 1.0) return 1.0;
                    final double c5 = (2.0 * Math.PI) / 4.5;
                    return t < 0.5
                            ? -(Math.pow(2.0, 20.0 * t - 10.0) * Math.sin((20.0 * t - 11.125) * c5)) / 2.0
                            : (Math.pow(2.0, -20.0 * t + 10.0) * Math.sin((20.0 * t - 11.125) * c5)) / 2.0 + 1.0;
                });

                default -> env -> 0;
            };
        }

        private static double easeOutBounce(double x) {
            final double n1 = 7.5625;
            final double d1 = 2.75;
            if (x < 1.0 / d1) {
                return n1 * x * x;
            } else if (x < 2.0 / d1) {
                x -= 1.5 / d1;
                return n1 * x * x + 0.75;
            } else if (x < 2.5 / d1) {
                x -= 2.25 / d1;
                return n1 * x * x + 0.9375;
            } else {
                x -= 2.625 / d1;
                return n1 * x * x + 0.984375;
            }
        }

        private boolean matchKeyword(String kw) {
            skipWs();
            int len = kw.length();
            if (s.startsWith(kw, i)) {
                int end = i + len;
                if (end >= s.length() || (!isIdentPart(s.charAt(end)) && s.charAt(end) != '.')) {
                    i = end;
                    skipWs();
                    return true;
                }
            }
            return false;
        }

        private void skipWs() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        private char peek() { return i < s.length() ? s.charAt(i) : '\0'; }
        private boolean match(char c) { skipWs(); if (peek() == c) { i++; return true; } return false; }
        private boolean match2(char a, char b) { skipWs(); if (i + 1 < s.length() && s.charAt(i) == a && s.charAt(i + 1) == b) { i += 2; return true; } return false; }
        private void expect(char c) { if (!match(c)) throw new RuntimeException("expected '" + c + "' at " + i); }

        private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
        private static boolean isIdentStart(char c) { return c == '_' || (c >= 'a' && c <= 'z'); }
        private static boolean isIdentPart(char c) { return isIdentStart(c) || isDigit(c); }
    }
}
