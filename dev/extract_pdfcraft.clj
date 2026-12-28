(ns extract-pdfcraft
  "Derive resources/hive_artcraft/catalogs/pdfcraft.edn from a PdfCraft checkout.
   Run from this repository: clojure -M:dev -m extract-pdfcraft [root]
   Default root: ../clones-ref/pdfcraft. PdfCraft has no `cmd!` registry and no
   docs/control-protocol.md, so it needs its own parsers:
   - engine:  `c(id, label, menu, shortcut, needs, icon)` / `ct(...)` rows of
              `pub const COMMANDS` in crates/engine/src/commands.rs (ct = shortcut yields to text fields)
   - mcp:     `t(name, title, description)` builder rows of crates/automation/src/tools.rs, with
              the .ro() / .destructive() / .cmd(id) modifiers of the chain that follows
   - control: the ui.* method arms of crates/ui-egui/src/control.rs (no engine.execute exists) and
              the craft-libs method tables it calls (ui.click, ui.key, ..), read at the commit
              Cargo.lock pins; set CRAFT_LIBS to a craft-libs clone that holds it
   Pure reads of the reference checkout; never runs the app."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [artcraft-extract :as x]
            [rust-macro :as rm]
            [clojure.java.shell :as sh]))

(def default-root "../clones-ref/pdfcraft")

(defn rust-string
  "Decode a plain Rust string literal (\"...\"), or nil when the field is not one."
  [s]
  (when (and (str/starts-with? s "\"") (str/ends-with? s "\"") (< 1 (count s)))
    (-> (subs s 1 (dec (count s)))
        (str/replace #"\\u\{([0-9a-fA-F]+)\}" (fn [[_ hex]] (String. (Character/toChars (Integer/parseInt hex 16)))))
        (str/replace #"\\(.)" (fn [[_ c]] (case c "n" "\n" "t" "\t" "0" "\u0000" c))))))

(defn rows
  "The `nm(..)` rows of `text`: {:start :end :parts} with exactly `n` fields. Throws on another count
   or when the first field is not a string literal."
  [text nm n]
  (vec (for [{:keys [start end body fields]} (rm/calls text nm)]
         (if (and (= n (count fields)) (rust-string (first fields)))
           {:start start :end end :parts fields}
           (throw (ex-info (str "Unknown `" nm "(..)` row: " (subs body 0 (min 90 (count body))))
                           {:fields fields :expected n}))))))

(def menu-consts {"FILE" "File" "EDIT" "Edit" "VIEW" "View" "PAGES" "Pages" "HELP" "Help"})

(defn- option-string [s]
  (when-not (= "None" s)
    (or (some-> (re-matches #"Some\((\".*\")\)" s) second rust-string) (menu-consts s) s)))

(defn engine [root]
  (let [text (rm/code (slurp (io/file root "crates/engine/src/commands.rs")))
        from (str/index-of text "pub const COMMANDS")
        region (subs text from (str/index-of text "];" from))]
    (->> (concat (map #(assoc % :in-text true) (rows region "c" 6))
                 (map #(assoc % :in-text false) (rows region "ct" 6)))
         (sort-by :start)
         (mapv (fn [{:keys [in-text] [id label menu shortcut needs icon] :parts}]
                 (cond-> {:id (rust-string id) :label (rust-string label) :needs needs
                          :icon (rust-string icon) :in-text in-text}
                   (option-string menu) (assoc :menu (option-string menu))
                   (not= "None" shortcut) (assoc :shortcut shortcut)))))))

(defn mcp [root]
  (let [text (rm/code (slurp (io/file root "crates/automation/src/tools.rs")))
        tools (rows text "t" 3)]
    (mapv (fn [{:keys [end] [n t d] :parts} next-start]
            (let [chain (subs text (inc end) next-start)
                  chain (subs chain 0 (or (some #(str/index-of chain %) ["\n    ]" "\n]"]) (count chain)))
                  cmd (some-> (re-find #"\.cmd\((\"[^\"]*\")\)" chain) second rust-string)]
              (cond-> {:name (rust-string n) :title (rust-string t) :description (rust-string d)
                       :read-only (str/includes? chain ".ro()")
                       :destructive (str/includes? chain ".destructive()")
                       :source "crates/automation/src/tools.rs"}
                cmd (assoc :command cmd))))
          tools (concat (map :start (rest tools)) [(count text)]))))

(defn- control-files
  "crates/ui-egui/src/control.rs plus, since upstream split it into a module, every
   non-test file under crates/ui-egui/src/control/."
  [root]
  (let [single (io/file root "crates/ui-egui/src/control.rs")
        dir (io/file root "crates/ui-egui/src/control")]
    (concat (when (.isFile single) [single])
            (when (.isDirectory dir)
              (->> (file-seq dir)
                   (filter #(and (.isFile %) (str/ends-with? (.getName %) ".rs")
                                 (not (str/includes? (.getName %) "test"))))
                   (sort-by #(.getPath %)))))))

(defn craft-libs-revision
  "The craft-libs commit Cargo.lock resolves the `craft-automation` crate to; throws unless it is
   exactly one."
  [root]
  (let [revs (->> (re-seq #"name = \"craft-automation\"\nversion = \"[^\"]*\"\nsource = \"git\+https://github\.com/storytold/craft-libs[^\"#]*#([0-9a-f]{40})\""
                          (slurp (io/file root "Cargo.lock")))
                  (map second) distinct)]
    (if (= 1 (count revs))
      (first revs)
      (throw (ex-info "Cargo.lock does not pin one craft-automation revision" {:root (str root) :revisions (vec revs)})))))

(defn- git [dir & args]
  (apply sh/sh "git" "-C" (str dir) args))

(defn craft-libs-files
  "The [path text] files of craft-libs' crates/automation/src at `rev`, read with `git show` from a
   clone: $CRAFT_LIBS, a sibling of `root`, or a sibling of the clone `root` was made from (the
   drift probe extracts from a scratch copy). Throws when no clone holds that commit."
  [root rev]
  (let [origin (str/trim (:out (git root "remote" "get-url" "origin")))
        clones (cond->> [(io/file (.getAbsoluteFile (io/file root)) ".." "craft-libs")
                         (io/file origin ".." "craft-libs")]
                 (System/getenv "CRAFT_LIBS") (cons (io/file (System/getenv "CRAFT_LIBS"))))
        clone (first (filter #(and (.isDirectory ^java.io.File %)
                                   (zero? (:exit (git % "cat-file" "-e" (str rev "^{commit}")))))
                             clones))
        dir "crates/automation/src"]
    (when-not clone
      (throw (ex-info (str "No craft-libs clone holds " rev ", which has part of PdfCraft's control methods;"
                           " set CRAFT_LIBS to a clone and run `git fetch --depth 1 origin " rev "` in it")
                      {:revision rev :looked-in (mapv str clones)})))
    (for [path (str/split-lines (:out (git clone "ls-tree" "-r" "--name-only" rev dir)))
          :when (and (str/ends-with? path ".rs") (not (rm/test-file? path)))
          :let [{:keys [exit out err]} (git clone "show" (str rev ":" path))]]
      (if (zero? exit) [path (rm/code out)] (throw (ex-info (str "Cannot read craft-libs " path) {:err err}))))))

(defn method-tables
  "{fn-name [method ..]} of the `pub fn *_method(..)` tables in `files`: the `ui.*` literals each one
   matches on (`\"ui.x\" =>`, `method == \"ui.x\"`, `method != \"ui.x\"`)."
  [files]
  (into {} (for [[_ text] files
                 [_ end [_ nm]] (rm/matches #"pub fn (\w+_method)\b[^{]*\{" text)]
             [nm (->> (re-seq #"(?:[!=]=\s*)\"(ui\.[A-Za-z.]+)\"|\"(ui\.[A-Za-z.]+)\"\s*(?:=>|\|)"
                              (subs text end (rm/close-delim text end)))
                      (map #(or (second %) (nth % 2))) distinct vec)])))

(defn control
  "The control methods PdfCraft answers: its own match arms, and the tables of craft-libs
   (`input_method`, `dialog_method`, ..) its control code calls. Throws when an imported table is not
   in the library or names no method."
  [root]
  (let [app (x/source-files root "crates/ui-egui/src")
        own (str/join "\n" (map (comp rm/code slurp) (control-files root)))
        called (set (mapcat (fn [[_ text]]
                              (map second (re-seq #"(?:automation::(?:\w+::)*|dock_rpc::)(\w+_method)\b" text)))
                            app))
        tables (method-tables (craft-libs-files root (craft-libs-revision root)))]
    (when (empty? called) (throw (ex-info "PdfCraft calls no craft-libs method table" {:root (str root)})))
    (doseq [nm called]
      (when (empty? (tables nm)) (throw (ex-info (str "No methods found for craft-libs table " nm) {:table nm}))))
    (->> (re-seq #"\"(ui\.[A-Za-z.]+)\"\s*(?:=>|\||if\b)" own)
         (map second) (concat (mapcat tables called)) distinct sort vec)))

(defn extract
  "The catalog of the PdfCraft checkout at `root`, pinned to its HEAD sha."
  [root]
  {:reference-revision (x/head-sha root) :engine (engine root) :mcp (mcp root) :control (control root)})

(defn -main [& [root]]
  (let [catalog (extract (or root default-root))
        counts (update-vals (dissoc catalog :reference-revision) count)]
    (when (some zero? (vals counts)) (throw (ex-info "Incomplete extraction" counts)))
    (with-open [writer (io/writer "resources/hive_artcraft/catalogs/pdfcraft.edn")]
      (binding [*out* writer] (pprint/pprint catalog)))
    (println "Extracted pdfcraft" (:reference-revision catalog) "-" (:engine counts) "engine commands,"
             (:mcp counts) "MCP tools," (:control counts) "control methods")
    (shutdown-agents)))
