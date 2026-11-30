(ns hive.connectors.ddg.boundary.gil
  "Stratum 6, boundary: libpython-clj's with-gil as a function.

   with-gil is a macro, so a namespace calling it must compile against
   libpython-clj. This one does, and is only ever loaded through
   requiring-resolve from boundary.python on the first Python call: loading
   it loads libpython-clj's namespaces but starts no interpreter."
  (:require [libpython-clj2.python :as py]
            [libpython-clj2.python.ffi :as ffi]))

;; SPDX-License-Identifier: MIT

(defn call-with-gil
  "(F) with this thread holding the GIL (reentrant: a thread that already
   holds it keeps it)."
  [f]
  (py/with-gil (f)))

(defn library-loaded?
  "Has libpython-clj already loaded a CPython library in this JVM (another
   addon's, or ours)?"
  []
  (boolean (ffi/library-loaded?)))
