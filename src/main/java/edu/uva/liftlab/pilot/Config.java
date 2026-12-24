package edu.uva.liftlab.pilot;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;

/**
 * Settings of the engine for a target system. All values are comma separated lists.
 *
 * Class patterns are class names, or prefixes that end in '*'. Methods are written as CLASS#METHOD
 * and stand for all overloads; calls are matched on subclasses of CLASS as well.
 */
final class Config {
    /** A method or, with an argument, one value of a call: CLASS#METHOD:ARGUMENT. */
    static final class MethodRef {
        final String cls;
        final String method;
        final String argument;

        MethodRef(String key, String s) {
            int hash = s.indexOf('#');
            int colon = s.indexOf(':', hash + 1);
            if (hash <= 0) {
                throw new IllegalArgumentException(key + ": expected CLASS#METHOD but got " + s);
            }
            cls = s.substring(0, hash);
            method = s.substring(hash + 1, colon < 0 ? s.length() : colon);
            argument = colon < 0 ? null : s.substring(colon + 1);
        }

        /** Which argument of the call: a number at the beginning of ARGUMENT, or 0. */
        int index() {
            return argument == null ? 0 : Integer.parseInt(argument.split(":")[0]);
        }

        /** The rest of ARGUMENT after a colon, or "". */
        String detail() {
            int colon = argument == null ? -1 : argument.indexOf(':');
            return colon < 0 ? "" : argument.substring(colon + 1);
        }

        String shortName() {
            return cls.substring(cls.lastIndexOf('.') + 1) + "." + method;
        }
    }

    /** Classes to instrument, and exceptions to this list. */
    final List<String> include;
    final List<String> exclude;
    /**
     * Library classes that are not instrumented but hold state. Objects of the copied types are copied
     * for each run with all objects that they refer to. The shared types are immutable or stand for
     * external resources. The engine reports library classes in neither list. The runtime reads these
     * settings, too.
     */
    final List<String> copiedTypes;
    final List<String> sharedTypes;
    /**
     * Instrumented classes whose fields have to be consistent with each other. A run copies all fields
     * of such an object when it copies the first one. The runtime reads this setting, too.
     */
    final List<String> snapshotTypes;
    /**
     * Fields, written as CLASS#FIELD, with collections of work in progress in production threads. A run
     * cannot wait for this work, so these collections are empty in a run.
     */
    final List<MethodRef> detachedFields;
    /**
     * Methods by which production releases memory outside of the Java heap. While a run is active, these
     * calls are deferred until its end.
     */
    final List<MethodRef> deferred;
    /** Classes whose methods are the steps of execution trees. */
    final List<String> trace;
    /** Threads and tasks that are not micro-forked although they contain a service loop. */
    final List<String> microForkExclude;
    /** Servlet filters whose doFilter receives the requests of other nodes and of operators. */
    final List<String> servletFilters;
    /** Calls that send a request; the argument is the index of the request object, or "this". */
    final List<MethodRef> httpSend;
    /**
     * Calls that pass a listener to a library, which calls it on another thread, with the index of the
     * listener argument. ":METHOD" after the index names the method that the library always calls last;
     * a run does not end before that call.
     */
    final List<MethodRef> callbacks;
    /** Calls that would close or change a shared object. A run skips them for objects of production. */
    final List<MethodRef> resources;
    /** Calls by which the target system reports an error; the argument is the index of the exception. */
    final List<MethodRef> errorReports;
    /** Methods that do nothing in pilot mode, because their effects cannot be isolated. */
    final List<MethodRef> pilotNoop;
    /**
     * Methods whose result production can take over from a pilot run if the inputs are the same:
     * transfers, which return a stream, and expensive functions, which return a serializable value. A
     * function may change primitive fields and strings of its object and write one file, but have no
     * other side effects. The argument lists the inputs that determine the result, joined by '+': the
     * index of an argument, "new.INDEX" for an argument of the constructor, or the name of a field;
     * ".NAME" at the end selects an entry of a map.
     */
    final List<MethodRef> reusable;
    /**
     * Fault injection: methods whose production calls can be suspended, or that can be made to throw the
     * given exception class.
     */
    final List<MethodRef> hold;
    final List<MethodRef> fault;

    private final Map<String, List<MethodRef>> unused = new LinkedHashMap<>();

    Config(Properties p) {
        TreeSet<String> unknown = new TreeSet<>(p.stringPropertyNames());
        include = list(p, "include", unknown);
        exclude = list(p, "exclude", unknown);
        copiedTypes = list(p, "copied_types", unknown);
        sharedTypes = list(p, "shared_types", unknown);
        snapshotTypes = list(p, "snapshot_types", unknown);
        detachedFields = methods(p, "detached_fields", unknown);
        deferred = methods(p, "deferred_methods", unknown);
        trace = list(p, "trace_classes", unknown);
        microForkExclude = list(p, "microfork_exclude", unknown);
        servletFilters = list(p, "servlet_filters", unknown);
        httpSend = methods(p, "http_send_calls", unknown);
        callbacks = methods(p, "callback_calls", unknown);
        resources = methods(p, "resource_calls", unknown);
        errorReports = methods(p, "error_report_calls", unknown);
        pilotNoop = methods(p, "pilot_noop_methods", unknown);
        reusable = methods(p, "reusable_results", unknown);
        hold = methods(p, "hold_methods", unknown);
        fault = methods(p, "fault_methods", unknown);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("unknown settings: " + unknown);
        }
        if (include.isEmpty()) {
            throw new IllegalArgumentException("the setting include is missing");
        }
    }

    static Config load(String file) throws IOException {
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(file)) {
            p.load(in);
        }
        return new Config(p);
    }

    private static List<String> list(Properties p, String key, TreeSet<String> unknown) {
        unknown.remove(key);
        List<String> l = new ArrayList<>();
        for (String s : p.getProperty(key, "").split(",")) {
            if (!s.trim().isEmpty()) {
                l.add(s.trim());
            }
        }
        return l;
    }

    private List<MethodRef> methods(Properties p, String key, TreeSet<String> unknown) {
        List<MethodRef> l = new ArrayList<>();
        for (String s : list(p, key, unknown)) {
            l.add(new MethodRef(key, s));
        }
        unused.put(key, new ArrayList<>(l));
        return l;
    }

    static boolean matches(List<String> patterns, String name) {
        for (String p : patterns) {
            if (p.endsWith("*") ? name.startsWith(p.substring(0, p.length() - 1)) : name.equals(p)) {
                return true;
            }
        }
        return false;
    }

    boolean instruments(String cls) {
        return matches(include, cls) && !matches(exclude, cls);
    }

    static MethodRef find(List<MethodRef> refs, String cls, String method) {
        for (MethodRef r : refs) {
            if (r.cls.equals(cls) && r.method.equals(method)) {
                return r;
            }
        }
        return null;
    }

    void used(MethodRef r) {
        unused.values().forEach(l -> l.remove(r));
    }

    /** Entries that matched nothing, for example because of a typing error or another version of the system. */
    List<String> unusedEntries() {
        List<String> l = new ArrayList<>();
        unused.forEach((key, refs) -> refs.forEach(r -> l.add(key + ": " + r.cls + "#" + r.method)));
        return l;
    }
}
