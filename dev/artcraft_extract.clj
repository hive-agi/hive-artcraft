(ns artcraft-extract
  "Shared catalog extraction for vectorcraft-shaped Crafting Apps (lightcraft, designcraft,
   deckcraft, gridcraft): the Rust `cmd!` registry under crates/engine/src (rust-macro reads the
   macro's arms from its own definition), the `tool(` declarations of crates/mcp/src/tools.rs and
   the method table of docs/control-protocol.md. A command or tool the parser cannot read stops the
   extraction. Pure reads of a reference checkout; never runs the app."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [rust-macro :as rm]))

(defn calls [text marker]
  (loop [at 0 found []]
    (if-let [start (str/index-of text marker at)]
      (let [open (+ start (count marker))
            end (loop [i open depth 1 quoted false escaped false]
                  (when (= i (count text))
                    (throw (ex-info "Unclosed Rust invocation" {:marker marker :start start})))
                  (let [ch (.charAt text i)
                        depth' (if quoted depth (case ch \( (inc depth) \) (dec depth) depth))
                        quoted' (if (and (= ch \") (not escaped)) (not quoted) quoted)
                        escaped' (and quoted (= ch \\) (not escaped))]
                    (if (zero? depth') i
                        (recur (inc i) depth' quoted' escaped'))))]
        (recur (inc end) (conj found (subs text open end))))
      found)))

(defn fields [body]
  (loop [i 0 start 0 depth 0 quoted false escaped false result []]
    (if (= i (count body))
      (conj result (str/trim (subs body start)))
      (let [ch (.charAt body i)
            delim? (and (not quoted) (zero? depth) (= ch \,))
            depth' (if quoted depth (case ch \( (inc depth) \[ (inc depth) \{ (inc depth)
                                            \) (dec depth) \] (dec depth) \} (dec depth) depth))
            quoted' (if (and (= ch \") (not escaped)) (not quoted) quoted)
            escaped' (and quoted (= ch \\) (not escaped))]
        (recur (inc i) (if delim? (inc i) start) depth' quoted' escaped'
               (if delim? (conj result (str/trim (subs body start i))) result))))))

(defn literal [s]
  (try (edn/read-string s) (catch Exception _ s)))

(defn split-on [text delimiter]
  (loop [start 0 pieces []]
    (if-let [at (str/index-of text delimiter start)]
      (recur (+ at (count delimiter)) (conj pieces (subs text start at)))
      (conj pieces (subs text start)))))

(defn backtick-values [text]
  (loop [at 0 values []]
    (if-let [open (str/index-of text "`" at)]
      (if-let [close (str/index-of text "`" (inc open))]
        (recur (inc close) (conj values (subs text (inc open) close)))
        values)
      values)))

(defn source-files
  "The non-test .rs files under `dir` of `root` as [relative-path code], sorted by path; `code` has
   test modules and whole-line comments removed."
  [root dir]
  (let [base (str (.getPath (io/file root)) "/")]
    (->> (file-seq (io/file root dir))
         (filter #(and (.isFile %) (str/ends-with? (.getName %) ".rs")))
         (map (fn [f] [(str/replace-first (.getPath f) base "") f]))
         (remove (comp rm/test-file? first))
         (sort-by first)
         (mapv (fn [[path f]] [path (rm/code (slurp f))])))))

(defn engine
  "Every registered command under crates/engine/src: `cmd!` calls of any arm the macro declares,
   wrapper macros over `cmd!`, and bare `CommandSpec { id: .. }` literals. Throws on a call it
   cannot read (see rust-macro) and on a `fn spec(id: ..) -> CommandSpec` helper, which it does not
   expand."
  [root]
  (let [files (source-files root "crates/engine/src")]
    (doseq [[path text] files]
      (when-let [m (re-find #"fn \w+\([^)]*\bid: &'static str[^)]*\)\s*->\s*(?:\w+::)*CommandSpec" text)]
        (throw (ex-info (str "Command helper fn is not expanded: " path) {:source path :helper m}))))
    (->> (concat (rm/registered files "cmd" 7 4) (rm/wrapped files "cmd" 7 4) (rm/literals files))
         (sort-by :id) vec)))

(def library-names
  "Tool names an app takes from a craft-libs constant instead of writing the literal
   (craft-libs crates/control/src/agents/folders.rs)."
  {"FOLDERS_TOOL" "agent_folders"})

(defn mcp
  "The `tool(name, title, description, schema, ..)` declarations of crates/mcp/src/tools.rs. Throws
   on a declaration whose name is neither a literal nor one of `library-names`."
  [root]
  (let [path "crates/mcp/src/tools.rs"]
    (vec (for [{parts :fields} (rm/calls (rm/code (slurp (io/file root path))) "tool")
               :let [nm (if (rm/string-lit? (first parts))
                          (literal (first parts))
                          (library-names (last (str/split (first parts) #"::"))))]]
           (if (and nm (<= 5 (count parts)))
             {:name nm :title (literal (second parts))
              :description (literal (nth parts 2))
              ;; Rust composes schema expressions dynamically; keep the exact expression.
              :input-schema-source (nth parts 3)
              :source path}
             (throw (ex-info (str "Unknown tool declaration in " path ": " (first parts))
                             {:source path :fields parts})))))))

(def method-re #"^[a-z][A-Za-z]*(?:\.[A-Za-z]+)+$")

(defn control
  "Methods of the first `| Method |` table of docs/control-protocol.md. Rows that document an
   engine command (`engine.execute {command: ...}`) are engine vocabulary and are skipped."
  [root]
  (let [lines (str/split-lines (slurp (io/file root "docs/control-protocol.md")))
        rows (->> lines (drop-while #(not (str/starts-with? % "| Method |")))
                  (drop 2) (take-while #(str/starts-with? % "|")))]
    (->> rows
         (mapcat (fn [row]
                   (let [cell (second (split-on row "|"))
                         methods (backtick-values cell)
                         prefix (first methods)]
                     (when-not (and prefix (str/starts-with? prefix "engine.execute {"))
                       (->> methods
                            (map (fn [method]
                                   (if (and (str/starts-with? method ".") (str/includes? prefix "."))
                                     (str (subs prefix 0 (inc (str/last-index-of prefix "."))) (subs method 1))
                                     method)))
                            (filter #(re-matches method-re %)))))))
         distinct sort vec)))

(defn head-sha [root]
  (let [{:keys [exit out err]} (sh/sh "git" "-C" (str root) "rev-parse" "HEAD")]
    (when-not (zero? exit) (throw (ex-info "Cannot read reference HEAD" {:root root :err err})))
    (str/trim out)))

(defn extract
  "The catalog of the reference checkout at `root`, pinned to its HEAD sha."
  [root]
  {:reference-revision (head-sha root) :engine (engine root) :mcp (mcp root) :control (control root)})

(defn extract!
  "Write `app`'s catalog, extracted from `root`, to resources/hive_artcraft/catalogs/<app>.edn."
  [app root]
  (let [catalog (extract root)
        counts (update-vals (dissoc catalog :reference-revision) count)
        dupes (keep (fn [[id n]] (when (< 1 n) id)) (frequencies (map :id (:engine catalog))))]
    (when (some zero? (vals counts))
      (throw (ex-info "Incomplete extraction" counts)))
    (when (seq dupes) (throw (ex-info (str "Duplicate command ids: " (vec dupes)) {:ids (vec dupes)})))
    (with-open [writer (io/writer (io/file "resources/hive_artcraft/catalogs" (str app ".edn")))]
      (binding [*out* writer] (pprint/pprint catalog)))
    (println "Extracted" app (:reference-revision catalog) "-" (:engine counts) "engine commands,"
             (:mcp counts) "MCP tools," (:control counts) "control methods")
    catalog))
