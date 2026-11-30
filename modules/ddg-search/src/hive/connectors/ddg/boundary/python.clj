(ns hive.connectors.ddg.boundary.python
  "Stratum 6, boundary: the ONLY code that touches CPython or the network.

   CPython is embedded through libpython-clj (no sidecar), resolved with
   requiring-resolve and started on the FIRST call, never at namespace load,
   so the addon loads and mounts on a host without a usable interpreter.

   One interpreter per JVM. If another addon already loaded CPython through
   libpython-clj (its library is loaded, or initialize! answers
   :already-initialized via Py_IsInitialized), it is REUSED: this namespace
   never re-initialises or replaces it, it only appends the venv's
   site-packages to sys.path. Health reports which interpreter is in use
   (:python/executable, :python/reused?).

   GIL: every Python call runs on ONE dedicated daemon thread
   (\"hive-ddg-python\", a single-thread executor) and, on it, inside
   libpython-clj's reentrant with-gil (boundary.gil). The executor bounds this
   addon to one in-flight Python call and keeps its GIL use on one thread;
   with-gil makes each call correct whatever thread state another addon left.
   Callers wait with a timeout and get an Err, never a hung search.

   Only strings and plain maps leave this namespace: Python values are
   converted to JVM data while the GIL is held."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hive-dsl.result :as r]
            [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m])
  (:import (java.util.concurrent Callable ExecutorService Executors Future ThreadFactory TimeUnit TimeoutException)))

;; SPDX-License-Identifier: MIT

(def required-modules ["curl_cffi" "ddgs"])

(defn install-command
  "The documented install command for SETTINGS' venv."
  [{:ddg/keys [venv python]}]
  (str "uv venv --python 3.12 " venv " && uv pip install --python " python
       " -r modules/ddg-search/python/requirements.txt"))

(m/=> install-command [:=> [:cat [:map [:ddg/venv :string] [:ddg/python :string]]] :string])

(defn- py [sym] (requiring-resolve (symbol "libpython-clj2.python" (name sym))))
(defn- gil [sym] (requiring-resolve (symbol "hive.connectors.ddg.boundary.gil" (name sym))))

(def ^:private helper-module "_hive_connectors_ddg")

(def ^:private bootstrap
  "Python run once per JVM. The helpers live in their own module object, so
   no global of another addon is touched."
  "import sys, types
if '_hive_connectors_ddg' not in sys.modules:
    _hcd = types.ModuleType('_hive_connectors_ddg')
    exec('''
import importlib
def missing(names):
    out = []
    for n in names:
        try:
            importlib.import_module(n)
        except Exception as e:
            out.append(n + ' (' + type(e).__name__ + ')')
    return out

def post_form(url, fields, headers, impersonate, timeout):
    from curl_cffi import requests as creq
    r = creq.post(url, data=dict(fields), headers=dict(headers), impersonate=impersonate, timeout=timeout)
    return {'status': int(r.status_code), 'body': r.text}

def ddgs_text(query, backend, region, timelimit, max_results):
    from ddgs import DDGS
    rows = DDGS().text(query, region=region, timelimit=timelimit, backend=backend, max_results=max_results)
    return [{'title': str(x.get('title') or ''), 'href': str(x.get('href') or ''), 'body': str(x.get('body') or '')} for x in (rows or [])]
''', _hcd.__dict__)
    sys.modules['_hive_connectors_ddg'] = _hcd
    del _hcd
")

(defn- site-packages [venv]
  (let [lib (io/file venv "lib")]
    (some (fn [^java.io.File d] (let [sp (io/file d "site-packages")] (when (.isDirectory sp) (str sp))))
          (sort (or (.listFiles lib) [])))))

(defn- start!
  "Start CPython, or join the one already running. Runs on the Python
   thread WITHOUT the GIL (there is no interpreter to hold it yet). Answers
   whether an interpreter was reused."
  [{:ddg/keys [python]}]
  (let [initialize! (py 'initialize!)]
    (when-not initialize! (throw (ex-info "libpython-clj is not on the classpath" {})))
    (if ((gil 'library-loaded?))
      true
      (= :already-initialized
         (if (.exists (io/file python))
           (initialize! :python-executable python)
           (initialize!))))))

(defn- prepare
  "Under the GIL: venv site-packages appended to sys.path, the helper module
   installed, and the PythonStatus read back."
  [{:ddg/keys [venv] :as settings} reused?]
  (let [sp (site-packages venv)
        run! (py 'run-simple-string)
        ->jvm (py '->jvm)]
    (run! (str "import sys\n"
               (when sp (str "if " (pr-str sp) " not in sys.path:\n    sys.path.append(" (pr-str sp) ")\n"))))
    (run! bootstrap)
    (let [mod ((py 'import-module) helper-module)
          sys ((py 'import-module) "sys")
          missing (vec (->jvm ((py 'call-attr) mod "missing" required-modules)))
          exe (str (->jvm ((py 'get-attr) sys "executable")))
          ver (first (str/split (str (->jvm ((py 'get-attr) sys "version"))) #"\s"))]
      (cond-> {:python/state (if (seq missing) :degraded :ready)
               :python/executable exe :python/version ver :python/reused? (boolean reused?)}
        (seq missing)
        (assoc :python/missing missing
               :python/reason (str "Python modules missing in the interpreter " exe
                                   (when reused? " (started by another addon; only sys.path was extended)")
                                   (when-not sp (str "; no site-packages under " venv)))
               :python/install (install-command settings))))))

(defn- python-thread
  "The single Python thread. It inherits the creating thread's context
   classloader: libpython-clj's native loading resolves through it, and an
   executor thread's default one cannot see a dynamically added classpath."
  ^ExecutorService []
  (let [loader (.getContextClassLoader (Thread/currentThread))]
    (Executors/newSingleThreadExecutor
     (reify ThreadFactory
       (newThread [_ runnable]
         (doto (Thread. ^Runnable runnable "hive-ddg-python")
           (.setDaemon true)
           (.setContextClassLoader loader)))))))

(defn- first-line
  "T as one line. A Python error's message is its traceback; its LAST line
   (\"ValueError: ...\") is the one that says what went wrong."
  [t]
  (let [lines (remove str/blank? (str/split-lines (str (ex-message t))))
        line (if (some-> (first lines) (str/starts-with? "Traceback")) (last lines) (first lines))]
    (str (.getSimpleName (class t)) ": " (str/trim (str line)))))

(defn- on-python-thread
  "Result of (F) run on the gateway's Python thread, under the GIL when
   GIL? is true, waiting at most TIMEOUT-MS. Any throwable is an Err of
   CATEGORY."
  [{:keys [^ExecutorService executor]} gil? timeout-ms category f]
  (let [task (fn []
               (try (r/ok (if gil? ((gil 'call-with-gil) f) (f)))
                    (catch Throwable t (r/err category {:message (first-line t)}))))
        ^Future fut (.submit executor ^Callable task)]
    (try (.get fut (long timeout-ms) TimeUnit/MILLISECONDS)
         (catch TimeoutException _
           (.cancel fut true)
           (r/err :python/timeout {:message (str "the Python call took longer than " timeout-ms " ms")}))
         (catch Throwable t
           (r/err category {:message (first-line t)})))))

(defn- unavailable [settings message]
  {:python/state :unavailable
   :python/reason (str "CPython could not start through libpython-clj: " message)
   :python/install (install-command settings)})

(defn- ensure-started!
  "PythonStatus after starting (or joining) CPython once; later calls answer
   the cached status. A start that failed is not retried until `reset!`."
  [{:keys [settings status] :as gw}]
  (locking status
    (if (not= :not-started (:python/state @status))
      @status
      (let [timeout (:ddg/timeout-ms settings)
            started (on-python-thread gw false timeout :python/unavailable #(start! settings))
            prepared (r/bind started #(on-python-thread gw true timeout :python/unavailable
                                                         (fn [] (prepare settings %))))]
        (reset! status (if (r/ok? prepared) (:ok prepared) (unavailable settings (:message prepared))))))))

(defn- ready-or-err [gw]
  (let [st (ensure-started! gw)]
    (when-not (= :ready (:python/state st))
      (r/err :python/unavailable
             {:message (str (:python/reason st)
                            (when (seq (:python/missing st)) (str ": " (str/join ", " (:python/missing st))))
                            ". Install: " (:python/install st))}))))

(defn- call-helper [fname & args]
  (let [mod ((py 'import-module) helper-module)]
    ((py '->jvm) (apply (py 'call-attr) mod fname args))))

(defrecord LibPythonGateway [settings status executor]
  port/PythonGateway
  (-status [_] @status)

  (-post-form [this {:keys [url fields headers]}]
    (or (ready-or-err this)
        (r/bind (on-python-thread this true (:ddg/timeout-ms settings) :ddg/request-failed
                                  #(call-helper "post_form" url fields headers
                                                (:ddg/impersonate settings) (:ddg/request-timeout-s settings)))
                (fn [resp] (r/ok {:status (long (get resp "status")) :body (str (get resp "body"))})))))

  (-ddgs-text [this {:keys [query backend region timelimit max-results]}]
    (or (ready-or-err this)
        (r/bind (on-python-thread this true (:ddg/timeout-ms settings) :ddgs/failed
                                  #(call-helper "ddgs_text" query backend region timelimit max-results))
                (fn [rows] (r/ok (mapv #(into {} %) rows)))))))

(defn gateway
  "A PythonGateway for SETTINGS. Construction starts no interpreter and sends
   no request; the Python thread is created idle."
  [settings]
  (->LibPythonGateway settings (atom {:python/state :not-started}) (python-thread)))

(m/=> gateway [:=> [:cat s/Settings] port/Gateway])

(defn probe!
  "Start (or join) CPython now and answer its PythonStatus. `connectors-ddg
   status` calls it on request; mounting never does."
  [gw]
  (ensure-started! gw))

(m/=> probe! [:=> [:cat port/Gateway] s/PythonStatus])

(defn close!
  "Stop the gateway's Python thread. The interpreter itself stays: it is
   shared by the JVM and cannot be finalised safely."
  [{:keys [^ExecutorService executor]}]
  (.shutdownNow executor)
  nil)

(m/=> close! [:=> [:cat port/Gateway] :nil])
