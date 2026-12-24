package ca.atlasengine.multipart.mql;

import java.util.HashMap;
import java.util.Map;

/**
 * The Molang query and variable environment exposed to keyframe expressions as {@code query.*} / {@code q.*},
 * {@code variable.*} / {@code v.*}, and {@code temp.*} / {@code t.*}, read by the {@link Molang} evaluator.
 * {@code life_time} is threaded when available and otherwise approximated by {@code anim_time}.
 */
public class MQLData {
    private double time;
    private double lifeTime;
    private Map<String, Double> queries = Map.of();
    private Map<String, Double> baseVariables = Map.of();
    private Map<String, Double> localVariables;
    private Map<String, Double> temps;

    public void setQueries(Map<String, Double> queries) {
        this.queries = queries == null ? Map.of() : queries;
    }

    public boolean hasQuery(String name) {
        return queries.containsKey(name);
    }

    public double query(String name) {
        Double value = queries.get(name);
        return value != null ? value : 0.0;
    }

    /** Set read-only base variables (e.g. from {@code GenericModel.getMolangVariables()}). */
    public void setVariables(Map<String, Double> variables) {
        this.baseVariables = variables == null ? Map.of() : variables;
        this.localVariables = null;
    }

    public boolean hasVariable(String name) {
        return (localVariables != null && localVariables.containsKey(name)) || baseVariables.containsKey(name);
    }

    public double getVariable(String name) {
        if (localVariables != null) {
            Double v = localVariables.get(name);
            if (v != null) return v;
        }
        Double v = baseVariables.get(name);
        return v != null ? v : 0.0;
    }

    public void setVariable(String name, double value) {
        if (localVariables == null) localVariables = new HashMap<>(4);
        localVariables.put(name, value);
    }

    public boolean hasTemp(String name) {
        return temps != null && temps.containsKey(name);
    }

    public double getTemp(String name) {
        if (temps == null) return 0.0;
        Double v = temps.get(name);
        return v != null ? v : 0.0;
    }

    public void setTemp(String name, double value) {
        if (temps == null) temps = new HashMap<>(4);
        temps.put(name, value);
    }

    public void setTime(double time) {
        this.time = time;
    }

    public void setLifeTime(double lifeTime) {
        this.lifeTime = lifeTime;
    }

    /** Seconds since the current animation started (resets each loop). */
    public double anim_time() {
        return time;
    }

    /** Alias of {@link #anim_time()}. */
    public double time() {
        return time;
    }

    /** Seconds since the model spawned (does not reset on loop); approximated by anim_time if not supplied. */
    public double life_time() {
        return lifeTime;
    }

    /** Length of one server tick in seconds. */
    public double delta_time() {
        return 1.0 / 20.0;
    }
}
