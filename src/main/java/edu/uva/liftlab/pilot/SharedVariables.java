package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static edu.uva.liftlab.pilot.Code.J;

/**
 * Reports changes of the fields on which service loops depend to the runtime (paper appendix B.3),
 * which micro-forks the production threads in those loops:
 *
 * <pre>
 * x.closed = true;         SharedState.changed(x, "loops that read closed");
 * x.tasks.put(k, v);       SharedState.changed(x, "loops that read tasks");
 * x.tasks().put(k, v);     SharedState.mutated(map);
 * </pre>
 *
 * In the last case, the variable that refers to the object is not known statically. The runtime
 * checks whether a loop in which a production thread waits reads this object. For this check,
 * classes with loops get a generated method, POLLS, that lists the containers read by their loops.
 *
 * Only pilot methods contain these calls, so they have no cost in production.
 */
final class SharedVariables {
    private static final String SHARED = "org.pilot.concurrency.SharedState";
    /** Methods that change a collection, a map or an atomic variable. */
    private static final Pattern MUTATOR = Pattern.compile("(set|add|put|offer|remove|clear|push|pop|poll|take|drain"
            + "|replace|retain|merge|compute|compareAndSet|weakCompareAndSet|lazySet|getAnd|increment|decrement"
            + "|accumulate|update).*");

    private final Map<SootField, String> readers = new HashMap<>();
    /** Name of the generated methods, which the runtime calls. */
    private static final String POLLS = "polls$pilot";

    /** Containers that the loops read, by class with a loop. */
    private final Map<SootClass, Set<String>> polls = new LinkedHashMap<>();
    int writes;

    SharedVariables(ServiceLoops loops) {
        loops.readers.forEach((f, list) -> {
            readers.put(f, list.stream().map(r -> describe(f, r)).distinct().collect(Collectors.joining(",")));
            for (ServiceLoops.Reader r : list) {
                if (ServiceLoops.isContainer(f.getType()) && (r.path != null || f.isStatic())) {
                    poll(r.loop, (f.isStatic() ? "static|" : "field|" + r.path.stream()
                            .map(p -> name(p) + "|").collect(Collectors.joining())) + name(f));
                }
            }
        });
        loops.localReaders.forEach(m -> poll(m, "local"));
    }

    private void poll(SootMethod loop, String what) {
        polls.computeIfAbsent(loop.getDeclaringClass(), k -> new LinkedHashSet<>())
                .add(MicroFork.signature(loop, loop.getName() + Instrumenter.PILOT) + "|" + what);
    }

    /** Adds the lists of containers that loops read to their classes. */
    void declare() {
        polls.forEach((c, what) -> {
            SootMethod m = Code.newMethod(c, POLLS, Collections.emptyList(), RefType.v("java.lang.String"),
                    Modifier.PRIVATE | Modifier.STATIC | Code.SYNTHETIC);
            Body b = J.newBody(m);
            m.setActiveBody(b);
            b.getUnits().add(J.newReturnStmt(StringConstant.v(String.join(",", what))));
        });
    }

    int variables() {
        return readers.size();
    }

    private static String name(SootField f) {
        return f.getDeclaringClass().getName() + "." + f.getName();
    }

    private static String describe(SootField f, ServiceLoops.Reader r) {
        StringBuilder s = new StringBuilder(r.loop.getDeclaringClass().getName()).append('|')
                .append(MicroFork.signature(r.loop, r.loop.getName() + Instrumenter.PILOT));
        if (f.isStatic()) {
            return s.append("|static").toString();
        }
        if (r.path == null) {
            return s.append("|any").toString();
        }
        r.path.forEach(p -> s.append('|').append(name(p)));
        return s.toString();
    }

    private SootField watched(Value v) {
        SootField f = v instanceof FieldRef ? ((FieldRef) v).getFieldRef().resolve() : null;
        return f != null && readers.containsKey(f) ? f : null;
    }

    /**
     * Inserts the reports. Called before the fields are redirected.
     *
     * @return new local variables that a micro-fork does not restore; the method has to initialize them
     * with null
     */
    List<Local> instrument(Body b) {
        List<Local> kept = new ArrayList<>();
        Map<Local, Unit> owners = new HashMap<>(); // call to insert, by the local that holds the object
        for (Unit u : new ArrayList<>(b.getUnits())) {
            if (!(u instanceof AssignStmt)) {
                continue;
            }
            AssignStmt s = (AssignStmt) u;
            SootField written = watched(s.getLeftOp());
            SootField read = watched(s.getRightOp());
            if (written != null) {
                b.getUnits().insertAfter(changed(written, owner(s.getLeftOp())), s);
                writes++;
            } else if (read != null && s.getLeftOp() instanceof Local && isMutable(read.getType())) {
                Value owner = owner(s.getRightOp());
                if (owner instanceof Local && (b.getMethod().isStatic() || !owner.equals(b.getThisLocal()))) {
                    // the variable may be assigned again
                    Local keep = Code.local(b, "owner", owner.getType());
                    b.getUnits().insertBefore(J.newAssignStmt(keep, owner), s);
                    kept.add(keep);
                    owner = keep;
                }
                owners.put((Local) s.getLeftOp(), changed(read, owner));
            }
        }
        Map<Local, Integer> definitions = new HashMap<>();
        Set<Local> notNew = new HashSet<>();
        definitions(b, definitions, notNew);
        for (Unit u : new ArrayList<>(b.getUnits())) {
            Value target = mutated((Stmt) u);
            if (target instanceof Local && owners.containsKey(target) && definitions.get(target) == 1) {
                b.getUnits().insertAfter((Unit) owners.get(target).clone(), u);
                writes++;
            } else if (changesObject(target, notNew) && u.getDefBoxes().stream().noneMatch(d -> d.getValue() == target)) {
                b.getUnits().insertAfter(Code.invoke(Code.call(SHARED, "mutated", target)), u);
                writes++;
            }
        }
        return kept;
    }

    private static void definitions(Body b, Map<Local, Integer> count, Set<Local> notNew) {
        for (Unit u : b.getUnits()) {
            for (ValueBox d : u.getDefBoxes()) {
                if (d.getValue() instanceof Local) {
                    count.merge((Local) d.getValue(), 1, Integer::sum);
                    if (!(((DefinitionStmt) u).getRightOp() instanceof NewExpr)) {
                        notNew.add((Local) d.getValue());
                    }
                }
            }
        }
    }

    /**
     * Whether a method changes a container that it has not created itself. Such a method needs a pilot
     * version.
     */
    static boolean changesObjects(Body b) {
        Set<Local> notNew = new HashSet<>();
        definitions(b, new HashMap<>(), notNew);
        return b.getUnits().stream().anyMatch(u -> changesObject(mutated((Stmt) u), notNew));
    }

    private static boolean changesObject(Value target, Set<Local> notNew) {
        return target instanceof Local && notNew.contains(target) && ServiceLoops.isContainer(target.getType());
    }

    private static boolean isMutable(Type t) {
        return t instanceof ArrayType || t instanceof RefType && ((RefType) t).getClassName().startsWith("java.util.");
    }

    private static Value owner(Value ref) {
        return ref instanceof InstanceFieldRef ? ((InstanceFieldRef) ref).getBase() : NullConstant.v();
    }

    private Unit changed(SootField f, Value owner) {
        return Code.invoke(Code.call(SHARED, "changed", owner, StringConstant.v(readers.get(f))));
    }

    /**
     * The object that a statement changes. Calls of queue methods have already been replaced by calls of
     * their hooks.
     */
    private static Value mutated(Stmt s) {
        if (s instanceof AssignStmt && ((AssignStmt) s).getLeftOp() instanceof ArrayRef) {
            return ((ArrayRef) ((AssignStmt) s).getLeftOp()).getBase();
        }
        return s.containsInvokeExpr() && !(s.getInvokeExpr() instanceof DynamicInvokeExpr)
                && MUTATOR.matcher(s.getInvokeExpr().getMethodRef().name()).matches()
                ? Code.receiver(s.getInvokeExpr()) : null;
    }
}
