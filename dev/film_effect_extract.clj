(ns film-effect-extract
  "Catalog extraction for FilmCraft and EffectCraft, whose registries differ from the
   vectorcraft shape that artcraft-extract reads:
   - commands are the 7-field `cmd!` (EffectCraft adds an arm whose shortcut is a vector) and
     the 4-field `query!`, spread over the whole engine crate (FilmCraft: commands.rs plus
     sibling modules; EffectCraft: commands/*.rs plus a few crate-root modules);
   - every OTHER construct that builds commands (wrapper macros such as align_cmd!/label_cmd!/
     style_cmd!/fe!/res!, the per-module `spec(..)`/`query(..)` helper fns, bare
     `CommandSpec { .. }` literals) is NOT expanded. Each one is counted per source file and
     listed under the catalog's :unexpanded key, so the static catalog never hides a gap.
     The running app's `engine.commands` is the complete list.
   Pure reads of a reference checkout; never builds or runs the app."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [artcraft-extract :as x]
            [rust-macro :as rm]))

(defn rs-files
  "Non-test .rs files under `dir`, as [relative-path code], sorted."
  [root dir]
  (x/source-files root dir))

(defn engine-entries
  "cmd! (7 fields, any arm the macro declares) and query! (4 fields) commands of `files`
   ([[path text] ..]), path-qualified calls (`crate::query!(..)`) included. Throws on a call it
   cannot read. The run closure `|s, p| ..` holds a depth-0 comma, so trailing fields may be extra;
   the leading ones (id, label, menu, shortcut, params) are exact."
  [files]
  (concat (rm/registered files "cmd" 7 4) (rm/registered files "query" 4 2)))

(defn command-macros
  "Names of macro_rules! (other than cmd/query) whose body builds commands or their run fns."
  [files]
  (->> (for [[_ text] files
             [_ nm] (re-seq #"macro_rules!\s*(\w+)\s*\{" text)
             :let [start (str/index-of text (str "macro_rules! " nm))
                   body (subs text start (min (count text) (+ start 1200)))]
             :when (and (not (#{"cmd" "query"} nm))
                        (re-find #"CommandSpec|cmd!\(|spec\(|fn \$" body))]
         nm)
       distinct sort vec))

(defn unexpanded
  "Command-building sites the extractor does not expand: {:macro :count :source} per file. A
   closure helper (`let c = |id, ..| CommandSpec {..}`) is counted under its own name."
  [files]
  (let [with-literal "\\s*\""
        macros (command-macros files)
        counters (concat
                  (for [nm macros] [(str nm "!") (re-pattern (str "(?<![A-Za-z0-9_])" nm "!\\("))])
                  [["spec()" (rm/call-re "spec" with-literal)]
                   ["query()" (rm/call-re "query" with-literal)]
                   ["CommandSpec {}" #"CommandSpec\s*\{\s*id:\s*(?:\"|concat!)"]])]
    (vec (for [[path text] files
               [label re] (concat counters
                                  (for [[_ nm] (re-seq #"let (\w+) = \|id\b[^|]*\|\s*CommandSpec" text)]
                                    [(str nm "()") (rm/call-re nm with-literal)]))
               :let [n (count (re-seq re text))]
               :when (pos? n)]
           {:macro label :count n :source path}))))

(defn engine
  "Engine commands (deduplicated by id, sorted) and the unexpanded sites under `dir`."
  [root dir]
  (let [files (rs-files root dir)]
    {:engine (->> (engine-entries files)
                  (reduce (fn [m e] (if (contains? m (:id e)) m (assoc m (:id e) e))) {})
                  vals (sort-by :id) vec)
     :unexpanded (unexpanded files)}))

(defn rmcp-tools
  "rmcp `#[tool(..)]` attributed fns: tool name = fn name, plus description/title. Throws on a bare
   `#[tool]`, a `name = ..` override or an attribute no fn follows."
  [root path]
  (let [text (rm/code (slurp (io/file root path)))]
    (vec (for [[_ end [_ paren]] (rm/matches #"#\[tool\b(\()?" text)
               :let [close (when paren (rm/close-delim text end))
                     kv (into {} (keep #(some->> (re-matches #"(?s)(\w+)\s*=\s*(.*)" %) rest vec))
                              (when close (rm/fields (subs text end close))))
                     fn-name (when close (second (re-find #"fn\s+(\w+)" (subs text close))))]]
           (if (and fn-name (not (kv "name")))
             (cond-> {:name fn-name :description (str (x/literal (get kv "description" "\"\""))) :source path}
               (kv "title") (assoc :title (str (x/literal (kv "title")))))
             (throw (ex-info (str "Unknown #[tool] attribute in " path) {:source path :attribute kv})))))))

(defn tooldef-tools
  "`ToolDef { name, description, bridge_only, .. }` struct literals. A description held in a constant
   is kept as its Rust expression with :description-expr true. Throws on a name that is neither a
   literal nor one of artcraft-extract/library-names."
  [root path]
  (let [text (rm/code (slurp (io/file root path)))]
    (vec (for [[_ end] (rm/matches #"ToolDef\s*\{(?=\s*name:)" text)
               :let [kv (into {} (keep #(some->> (re-matches #"(?s)([a-z_]+)\s*:\s*(.*)" %) rest vec))
                              (rm/fields (subs text end (rm/close-delim text end))))
                     {nm "name" desc "description" bridge "bridge_only"} kv
                     tool-name (if (rm/string-lit? nm) (rm/rust-str nm) (x/library-names (last (str/split nm #"::"))))]]
           (if (and tool-name desc (#{"true" "false"} bridge))
             (cond-> {:name tool-name :description (rm/rust-str desc) :bridge-only (= "true" bridge) :source path}
               (not (rm/string-lit? desc)) (assoc :description (str/trim desc) :description-expr true))
             (throw (ex-info (str "Unknown ToolDef in " path ": " nm) {:source path :tool kv})))))))

(defn control
  "Methods in the first cell of every `| Method |` table of docs/control-protocol.md, up to the
   first heading matching `stop` (FilmCraft documents engine commands in later tables)."
  [root stop]
  (let [lines (str/split-lines (slurp (io/file root "docs/control-protocol.md")))
        lines (if stop (take-while #(not (re-find stop %)) lines) lines)]
    (loop [ls lines table? false out []]
      (if-let [l (first ls)]
        (cond
          (str/starts-with? l "| Method |") (recur (drop 2 ls) true out)
          (and table? (str/starts-with? l "|"))
          (let [cell (second (x/split-on l "|"))]
            (recur (rest ls) true (into out (filter #(re-matches x/method-re %) (x/backtick-values cell)))))
          :else (recur (rest ls) false out))
        (vec (sort (distinct out)))))))

(defn extract!
  "Write `app`'s catalog to resources/hive_artcraft/catalogs/<app>.edn and return it."
  [app catalog]
  (let [counts (update-vals (select-keys catalog [:engine :mcp :control]) count)]
    (when (some zero? (vals counts)) (throw (ex-info "Incomplete extraction" counts)))
    (with-open [w (io/writer (io/file "resources/hive_artcraft/catalogs" (str app ".edn")))]
      (binding [*out* w *print-length* nil *print-level* nil] (pprint/pprint catalog)))
    (println "Extracted" app (:reference-revision catalog) "-" (:engine counts) "engine,"
             (:mcp counts) "mcp," (:control counts) "control,"
             (reduce + (map :count (:unexpanded catalog))) "unexpanded sites in"
             (count (:unexpanded catalog)) "file/macro rows")
    catalog))
