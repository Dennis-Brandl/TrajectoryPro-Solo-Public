package com.trajectorypro.solo.engine.script

/**
 * The SCRIPT / GATE execution contract (spec D.3). Implementations run author JavaScript in a fresh,
 * sandboxed realm per run and map every failure to a single message string (D.3.2.5).
 *
 * All conversions (String(v), own-property rule, undefined -> null, state serialisation, truthiness)
 * happen inside the realm via [ScriptWrappers], so every runner uses identical text.
 */
interface ScriptRunner {
    /** One-shot SCRIPT (D.3.3). [outputSpecIds] null or empty means "every own enumerable key". */
    fun runOneShot(
        source: String,
        inputs: LinkedHashMap<String, String>,
        outputSpecIds: List<String>?,
    ): ScriptResult<Map<String, String?>>

    /** One run of a repeating SCRIPT (D.3.4). [stateJson] is the saved state JSON, or "" to start from `{}`. */
    fun runRepeating(
        source: String,
        inputs: LinkedHashMap<String, String>,
        outputSpecIds: List<String>?,
        stateJson: String,
    ): ScriptResult<RepeatingRun>

    /** GATE script (D.3.5): JavaScript truthiness of the return value; empty source is open. */
    fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean>
}

sealed interface ScriptResult<out T> {
    data class Ok<T>(val value: T) : ScriptResult<T>
    data class Failed(val message: String) : ScriptResult<Nothing>
}

/**
 * [stateJson] conventions: the `runRepeating` input `""` means "no saved state, start from `{}`".
 * In the result, null means the run's state serialised to `undefined` (the next run restarts from `{}`);
 * an empty source returns done=true with the input state echoed (`"{}"` when the input was `""`).
 */
data class RepeatingRun(val done: Boolean, val stateJson: String?, val outputs: Map<String, String?>)

object ScriptMessages {
    const val TIMEOUT_PREFIX = "Error: Script execution timed out after "
    const val UNREADABLE_ERROR = "Script failed (its error could not be read)"
    const val OOM = "Script ran out of memory"
    const val STOPPED = "Script stopped unexpectedly"
    const val SHUTDOWN = "Script engine shut down"
    const val RESULT_UNREADABLE = "Script result is not readable"
    const val STATE_NOT_JSON = "Script state is not JSON"
    const val STATE_TOO_BIG = "Script state exceeds 64 KB"
    const val OUTPUT_TOO_BIG = "Script outputs exceed 64 KB"
}

/**
 * Wrapper JS text, ported verbatim from the reference (step-handlers.ts SANDBOX_PRELUDE, SCRIPT_WRAPPER,
 * REPEAT_WRAPPER, GATE_WRAPPER). Each is an expression evaluating to one JSON string (the envelope).
 * Data enters as STRING globals: `__names`, `__argv`, `__outKeys`, `__src` (and `__stateIn`, repeating only).
 */
object ScriptWrappers {
    const val MAX_BYTES = 65_536

    const val DATA_NAMES = "__names"
    const val DATA_ARGV = "__argv"
    const val DATA_OUT_KEYS = "__outKeys"
    const val DATA_SRC = "__src"
    const val DATA_STATE_IN = "__stateIn"

    private val PRELUDE = listOf(
        "const __J = JSON.stringify, __P = JSON.parse, __S = String, __keysOf = Object.keys, __has = Object.prototype.hasOwnProperty,",
        "  __apply = Reflect.apply, __mk = Object.create, __F = Function;",
        "const __env = function(f) { const e = __mk(null); const ks = [\"error\", \"output\", \"done\", \"stateJson\", \"open\"];",
        "  for (let i = 0; i < ks.length; i++) { const k = ks[i]; if (__apply(__has, f, [k])) e[k] = f[k]; } return e; };",
        "const __compile = function(params, body) { return __apply(__F, undefined, params.concat([body])); };",
        "const __convert = function(out, keys) { const o = __mk(null); const ks = keys === null ? __keysOf(out) : keys;",
        "  for (let i = 0; i < ks.length; i++) { const k = ks[i]; if (!__apply(__has, out, [k])) continue;",
        "    const v = out[k]; o[k] = v === undefined ? null : __S(v); } return o; };",
    ).joinToString("\n")

    private val OUTER_CATCH =
        "} catch (__unreadable) { return \"{\\\"error\\\":\\\"${ScriptMessages.UNREADABLE_ERROR}\\\"}\"; }"

    val ONE_SHOT: String = listOf(
        "(function() {", PRELUDE, "try {", "const __output = {}, __keys = __P(__outKeys);",
        "try {",
        "const __fn = __compile(__P(__names).concat(['output']), __src);",
        "__apply(__fn, undefined, __P(__argv).concat([__output]));",
        "return __J(__env({ output: __convert(__output, __keys) }));",
        "} catch (e) { return __J(__env({ error: __S(e) })); }",
        OUTER_CATCH,
        "})()",
    ).joinToString("\n")

    val REPEATING: String = listOf(
        "(function() {", PRELUDE, "try {", "const __output = {}, __keys = __P(__outKeys);",
        "const __state = __stateIn === '' ? {} : __P(__stateIn);",
        "let __done, __kept;",
        "try {",
        "const __fn = __compile(__P(__names).concat(['output', 'state']), __src);",
        "const __ran = __apply(__fn, undefined, __P(__argv).concat([__output, __state]));",
        "__done = __ran[0] === true; __kept = __ran[1];",
        "} catch (e) { return __J(__env({ error: __S(e) })); }",
        "let __stateJson;",
        "try { __stateJson = __J(__kept); } catch (e) { return __J(__env({ error: '${ScriptMessages.STATE_NOT_JSON}' })); }",
        "let __out;",
        "try { __out = __convert(__output, __keys); } catch (e) { return __J(__env({ error: __S(e) })); }",
        "return __J(__env({ done: __done, stateJson: __stateJson === undefined ? null : __stateJson, output: __out }));",
        OUTER_CATCH,
        "})()",
    ).joinToString("\n")

    val GATE: String = listOf(
        "(function() {", PRELUDE, "try {",
        "try {",
        "const __verdict = __apply(__compile(__P(__names), __src), undefined, __P(__argv));",
        "return __J(__env({ open: __verdict ? true : false }));",
        "} catch (e) { return __J(__env({ error: __S(e) })); }",
        OUTER_CATCH,
        "})()",
    ).joinToString("\n")

    /**
     * Removes engine-specific and non-standard globals; `console` stays but is inert (D.3.1.3-4). Evaluated first in
     * every realm. Covers GraalJS shell builtins, Node / browser host APIs, the JavaScriptSandbox `android` bridge,
     * and the device-V8-only zone / locale leaks the reference (Node 24) lacks: `Temporal` (its `Now` and
     * `toLocaleString` follow the host zone), `Date.prototype.toTemporalInstant` (a way back to Temporal) and the
     * non-standard `Intl.v8BreakIterator` (host-default locale).
     */
    val SANITIZE: String = """
        (function(g) {
          var kill = ['print','printErr','load','loadWithNewGlobal','Java','Polyglot','Graal','quit','exit','readline','read',
            'readbuffer','performance','require','process','Buffer','setTimeout','setInterval','setImmediate',
            'clearTimeout','clearInterval','clearImmediate','queueMicrotask','structuredClone','fetch','XMLHttpRequest','URL',
            'URLSearchParams','TextEncoder','TextDecoder','atob','btoa','global','window','self','android','Temporal'];
          for (var i = 0; i < kill.length; i++) { try { delete g[kill[i]]; } catch (e) {} }
          try { delete g.Date.prototype.toTemporalInstant; } catch (e) {}
          try { if (g.Intl) delete g.Intl.v8BreakIterator; } catch (e) {}
          var noop = function() {}; var c = {};
          ['log','info','warn','error','debug','trace','dir','dirxml','table','group','groupCollapsed','groupEnd','time',
           'timeEnd','timeLog','count','countReset','assert','clear','profile','profileEnd','timeStamp','context']
            .forEach(function(m) { c[m] = noop; });
          Object.defineProperty(g, 'console', { value: c, writable: true, configurable: true, enumerable: false });
        })(globalThis);
    """.trimIndent()

    /**
     * Makes a realm that follows the host time zone / locale behave as the UTC / `en-US` reference realm (D.3.1.6).
     * Evaluated once per realm, after sanitising and before the data globals and wrapper; a no-op in a UTC / `en-US`
     * realm. Local-time `Date` getters/setters become their UTC counterparts, the multi-field constructor and
     * zone-less date-time parsing read fields as UTC, `Date` strings are built as a UTC realm builds them, and every
     * locale-sensitive API defaults to `en-US` (dates: time zone `UTC`) when the caller passes none.
     * Installed from one IIFE: originals live in its closure, no global name is added, and replaced properties keep
     * their attributes, `name` and `length`. [Date] is replaced by a wrapper sharing the original `Date.prototype`.
     * The behavioural target is the reference engine (Node/V8 with TZ=UTC), not the JVM stand-in: `toString` ends
     * `GMT+0000 (Coordinated Universal Time)`, the default zone resolves as `UTC`, and date-format output uses a
     * plain space where ICU puts U+202F, as V8 does in `format` and `toLocale*String` (not `formatToParts` or ranges).
     * In a realm without `Intl` (QuickJS) the `Date` part still applies and `Date.prototype.toLocale*String` give the
     * `en-US` default text from the UTC fields; other locale formatting stays the engine's own.
     */
    val ENV_SHIM: String = """
        (function (g) {
          'use strict';
          var O = Object, apply = Reflect.apply, construct = Reflect.construct, defProp = O.defineProperty,
            getDesc = O.getOwnPropertyDescriptor, ownNames = O.getOwnPropertyNames, create = O.create,
            isArray = Array.isArray, S = String, floor = Math.floor, exec = RegExp.prototype.exec,
            symToPrim = Symbol.toPrimitive, TE = TypeError;
          var TZ = 'UTC', LOCALE = 'en-US', TZ_SUFFIX = ' GMT+0000 (Coordinated Universal Time)',
            NNBSP = S.fromCharCode(0x202f);

          function shape(fn, orig) {
            defProp(fn, 'name', { value: orig.name, configurable: true });
            defProp(fn, 'length', { value: orig.length, configurable: true });
            return fn;
          }
          function replace(obj, key, fn) {
            var d = getDesc(obj, key);
            d.value = shape(fn, d.value);
            defProp(obj, key, d);
          }
          function copyStatics(to, from) {
            var ks = ownNames(from);
            for (var i = 0; i < ks.length; i++) {
              var k = ks[i];
              if (k !== 'prototype' && k !== 'length' && k !== 'name') defProp(to, k, getDesc(from, k));
            }
            defProp(to, 'prototype', getDesc(from, 'prototype'));
            var cd = getDesc(from.prototype, 'constructor');
            cd.value = to;
            defProp(from.prototype, 'constructor', cd);
          }
          function isObj(v) { return (typeof v === 'object' && v !== null) || typeof v === 'function'; }
          function loc(l) { return l === undefined || (isArray(l) && l.length === 0) ? LOCALE : l; }
          // V8 formats dates with U+0020 where newer ICU patterns use U+202F (narrow no-break space).
          function sp(x) {
            if (typeof x !== 'string') return x;
            var r = '';
            for (var i = 0; i < x.length; i++) { var ch = x[i]; r += ch === NNBSP ? ' ' : ch; }
            return r;
          }
          function dtfOpts(o) {
            if (o === undefined) return { timeZone: TZ };
            if (o === null) return o;
            var w = O(o);
            if (w.timeZone !== undefined) return o;
            return create(w, { timeZone: { value: TZ, writable: true, enumerable: true, configurable: true } });
          }

          // ---- Date: local fields are UTC fields ----
          var D = Date, DP = D.prototype, UTC = D.UTC, origParse = D.parse;
          var getTime = DP.getTime, setTime = DP.setTime, getTzo = DP.getTimezoneOffset;
          var uYear = DP.getUTCFullYear, uMonth = DP.getUTCMonth, uDate = DP.getUTCDate, uDay = DP.getUTCDay,
            uHours = DP.getUTCHours, uMinutes = DP.getUTCMinutes, uSeconds = DP.getUTCSeconds,
            uSetYear = DP.setUTCFullYear;
          var nLocale = DP.toLocaleString, nLocaleDate = DP.toLocaleDateString, nLocaleTime = DP.toLocaleTimeString;
          function tv(d) { return apply(getTime, d, []); }

          var fields = ['FullYear', 'Month', 'Date', 'Day', 'Hours', 'Minutes', 'Seconds', 'Milliseconds'];
          for (var i = 0; i < fields.length; i++) (function (f) {
            var get = DP['getUTC' + f];
            replace(DP, 'get' + f, ({ m() { return apply(get, this, []); } }).m);
            if (f === 'Day') return;
            var set = DP['setUTC' + f];
            replace(DP, 'set' + f, ({ m() { return apply(set, this, arguments); } }).m);
          })(fields[i]);
          if (typeof DP.getYear === 'function') {
            replace(DP, 'getYear', ({ m() { return apply(uYear, this, []) - 1900; } }).m);
          }
          if (typeof DP.setYear === 'function') {
            replace(DP, 'setYear', ({ m(year) {
              var t = tv(this), y = +year;
              if (y !== y) return apply(setTime, this, [NaN]);
              var yi = y < 0 ? -floor(-y) : floor(y);
              if (t !== t) apply(setTime, this, [0]);
              return apply(uSetYear, this, [yi >= 0 && yi <= 99 ? 1900 + yi : y]);
            } }).m);
          }
          replace(DP, 'getTimezoneOffset', ({ m() { var t = tv(this); return t !== t ? NaN : 0; } }).m);

          var WD = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
          var MO = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
          function p2(n) { return n < 10 ? '0' + n : '' + n; }
          function yearStr(y) { var s = '' + (y < 0 ? -y : y); while (s.length < 4) s = '0' + s; return y < 0 ? '-' + s : s; }
          function dateStr(d) {
            return WD[apply(uDay, d, [])] + ' ' + MO[apply(uMonth, d, [])] + ' ' + p2(apply(uDate, d, [])) + ' ' +
              yearStr(apply(uYear, d, []));
          }
          function timeStr(d) {
            return p2(apply(uHours, d, [])) + ':' + p2(apply(uMinutes, d, [])) + ':' + p2(apply(uSeconds, d, [])) + TZ_SUFFIX;
          }
          function toStr(d) { var t = tv(d); return t !== t ? 'Invalid Date' : dateStr(d) + ' ' + timeStr(d); }
          replace(DP, 'toString', ({ m() { return toStr(this); } }).m);
          replace(DP, 'toDateString', ({ m() { var t = tv(this); return t !== t ? 'Invalid Date' : dateStr(this); } }).m);
          replace(DP, 'toTimeString', ({ m() { var t = tv(this); return t !== t ? 'Invalid Date' : timeStr(this); } }).m);
          if (g.Intl !== undefined) {
            replace(DP, 'toLocaleString', ({ m(l, o) { return sp(apply(nLocale, this, [loc(l), dtfOpts(o)])); } }).m);
            replace(DP, 'toLocaleDateString', ({ m(l, o) { return sp(apply(nLocaleDate, this, [loc(l), dtfOpts(o)])); } }).m);
            replace(DP, 'toLocaleTimeString', ({ m(l, o) { return sp(apply(nLocaleTime, this, [loc(l), dtfOpts(o)])); } }).m);
          } else {
            // No Intl (QuickJS): the native methods ignore locale and options and read local time. Give the en-US
            // default text from the UTC fields instead (arguments are ignored, as the native methods ignore them).
            var locDate = function (d) {
              return (apply(uMonth, d, []) + 1) + '/' + apply(uDate, d, []) + '/' + apply(uYear, d, []);
            };
            var locTime = function (d) {
              var h = apply(uHours, d, []);
              return (h % 12 === 0 ? 12 : h % 12) + ':' + p2(apply(uMinutes, d, [])) + ':' + p2(apply(uSeconds, d, [])) +
                (h < 12 ? ' AM' : ' PM');
            };
            replace(DP, 'toLocaleString', ({ m() {
              var t = tv(this); return t !== t ? 'Invalid Date' : locDate(this) + ', ' + locTime(this);
            } }).m);
            replace(DP, 'toLocaleDateString', ({ m() { var t = tv(this); return t !== t ? 'Invalid Date' : locDate(this); } }).m);
            replace(DP, 'toLocaleTimeString', ({ m() { var t = tv(this); return t !== t ? 'Invalid Date' : locTime(this); } }).m);
          }

          // Zone-less date-time strings: ISO forms get an explicit 'Z'; other forms an explicit ' GMT' when the
          // engine accepts it, else the wall-clock fields of the local reading are re-read as UTC.
          var ISO_LOCAL = /^(?:[+-]\d{6}|\d{4})(?:-\d{2}(?:-\d{2})?)?T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?$/;
          var ISO_ANY = /^(?:[+-]\d{6}|\d{4})(?:-\d{2}(?:-\d{2})?)?(?:T|$)/;
          // A numeric offset counts only after a time (and an optional AM/PM marker), so the year in '07-01-2026' /
          // '01-Jul-2026' is not an offset.
          var HAS_ZONE = /\b(?:GMT|UTC|UT|Z|[ECMP][SD]T)\b|\d{1,2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:\s*[AP]M)?\s*[+-]\d{2}:?\d{2}\s*(?:\([^)]*\)\s*)?$/i;
          function utcParse(s) {
            if (apply(exec, ISO_LOCAL, [s]) !== null) return origParse(s + 'Z');
            if (apply(exec, ISO_ANY, [s]) !== null) return origParse(s);
            var t = origParse(s);
            if (t !== t || apply(exec, HAS_ZONE, [s]) !== null) return t;
            var u = origParse(s + ' GMT');
            if (u === u) return u;
            return t - apply(getTzo, new D(t), []) * 60000;
          }
          function toPrimitive(x) {
            var ex = x[symToPrim];
            if (ex !== undefined && ex !== null) {
              if (typeof ex !== 'function') throw new TE('Symbol.toPrimitive is not a function');
              var r = apply(ex, x, ['default']);
              if (isObj(r)) throw new TE('Cannot convert object to primitive value');
              return r;
            }
            var ms = ['valueOf', 'toString'];
            for (var k = 0; k < 2; k++) {
              var f = x[ms[k]];
              if (typeof f === 'function') { var v = apply(f, x, []); if (!isObj(v)) return v; }
            }
            throw new TE('Cannot convert object to primitive value');
          }
          function isDate(x) { try { tv(x); return true; } catch (e) { return false; } }

          var DateShim = function Date(year, monthIndex, day, hours, minutes, seconds, ms) {
            if (new.target === undefined) return toStr(new D());
            var n = arguments.length;
            if (n === 0) return construct(D, [], new.target);
            if (n > 1) return construct(D, [apply(UTC, D, arguments)], new.target);
            var v = arguments[0], t;
            if (isObj(v) && isDate(v)) t = tv(v);
            else {
              var p = isObj(v) ? toPrimitive(v) : v;
              t = typeof p === 'string' ? utcParse(p) : p;
            }
            return construct(D, [t], new.target);
          };
          copyStatics(DateShim, D);
          replace(DateShim, 'parse', ({ m(s) {
            if (typeof s === 'symbol') throw new TE('Cannot convert a Symbol value to a string');
            return utcParse(S(s));
          } }).m);
          var gd = getDesc(g, 'Date');
          gd.value = DateShim;
          defProp(g, 'Date', gd);

          // ---- Intl constructors and locale-sensitive methods default to en-US (dates: UTC) ----
          var I = g.Intl;
          var WM = WeakMap, wmGet = WM.prototype.get, wmSet = WM.prototype.set, wmHas = WM.prototype.has;
          // Instances whose locale the shim defaulted. V8 resolves an explicit 'en-US' PluralRules to 'en', but its
          // default-locale instances report 'en-US'; resolvedOptions restores that for defaulted instances.
          var defaulted = new WM();
          function wrapIntl(name, isDtf) {
            var C = I[name];
            if (typeof C !== 'function') return;
            var W = shape(function () {
              var l = arguments[0], args = [loc(l), isDtf ? dtfOpts(arguments[1]) : arguments[1]];
              var r = new.target === undefined ? apply(C, this, args) : construct(C, args, new.target);
              if (loc(l) !== l && isObj(r)) apply(wmSet, defaulted, [r, true]);
              return r;
            }, C);
            copyStatics(W, C);
            var ro = C.prototype.resolvedOptions;
            if (typeof ro === 'function') replace(C.prototype, 'resolvedOptions', ({ m() {
              var o = apply(ro, this, []);
              if (isObj(o) && o.locale === 'en' && apply(wmHas, defaulted, [this])) o.locale = LOCALE;
              return o;
            } }).m);
            var d = getDesc(I, name);
            d.value = W;
            defProp(I, name, d);
          }
          function spaced(f) { return (date) => sp(f(date)); } // anonymous, length 1, like the bound native
          if (I) {
            var DTFP = I.DateTimeFormat.prototype, fmtDesc = getDesc(DTFP, 'format'), fmtGet = fmtDesc.get;
            var bound = new WM();
            fmtDesc.get = shape(getDesc({ get format() {
              var f = apply(fmtGet, this, []), w = apply(wmGet, bound, [f]);
              if (w === undefined) {
                w = spaced(f);
                apply(wmSet, bound, [f, w]);
              }
              return w;
            } }, 'format').get, fmtGet);
            defProp(DTFP, 'format', fmtDesc);
            wrapIntl('DateTimeFormat', true);
            var plain = ['NumberFormat', 'Collator', 'PluralRules', 'RelativeTimeFormat', 'ListFormat', 'DisplayNames',
              'Segmenter', 'DurationFormat'];
            for (var c = 0; c < plain.length; c++) wrapIntl(plain[c], false);
          }
          var NP = Number.prototype, numTL = NP.toLocaleString;
          replace(NP, 'toLocaleString', ({ m(l, o) { return apply(numTL, this, [loc(l), o]); } }).m);
          // QuickJS's BigInt.prototype has no own toLocaleString (it inherits Object.prototype's).
          if (typeof BigInt === 'function' && getDesc(BigInt.prototype, 'toLocaleString') !== undefined) {
            var BP = BigInt.prototype, bigTL = BP.toLocaleString;
            replace(BP, 'toLocaleString', ({ m(l, o) { return apply(bigTL, this, [loc(l), o]); } }).m);
          }
          var SP = String.prototype, lc = SP.localeCompare, tlu = SP.toLocaleUpperCase, tll = SP.toLocaleLowerCase;
          replace(SP, 'localeCompare', ({ m(that, l, o) { return apply(lc, this, [that, loc(l), o]); } }).m);
          replace(SP, 'toLocaleUpperCase', ({ m(l) { return apply(tlu, this, [loc(l)]); } }).m);
          replace(SP, 'toLocaleLowerCase', ({ m(l) { return apply(tll, this, [loc(l)]); } }).m);
        })(globalThis);
    """.trimIndent()

    /** The function body a repeating script compiles to (D.3.4). */
    fun repeatBody(source: String): String =
        "const __result = (function() {\n$source\n})();\nreturn [__result === true, state];"
}
