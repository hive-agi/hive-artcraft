(ns sound-material-texture-extract
  "Catalog extraction for SoundCraft, MaterialCraft and TextureCraft:
   - all three register 7-field `cmd!` commands across crates/engine/src, read with
     film-effect-extract/engine; SoundCraft's wrapper macros (toggle!, flag!, radio!, option!) are
     counted under :unexpanded;
   - SoundCraft's MCP tools are the `tool(..)` calls of its CLI server, the other two serve rmcp
     #[tool] fns;
   - control vocabularies come from each docs/control-protocol.md, restricted to what the running
     app's `--control PORT` channel answers (see `control-where` and `control-first-cell`).
   Pure reads of a reference checkout; never builds or runs the apps."
  (:require [clojure.string :as str]
            [clojure.java.io :as io]
            [artcraft-extract :as x]
            [film-effect-extract :as fe]
            [rust-macro :as rm]))

(defn sound-engine
  "SoundCraft engine commands (`cmd!` of any arm the macro declares, deduplicated by id, sorted) and
   the wrapper-macro sites the static extractor does not expand."
  [root]
  (fe/engine root "crates/engine/src"))

(defn sound-mcp
  "`tool(name, description, props, required)` definitions of crates/automation/src/mcp.rs
   (served by `soundcraft-cli mcp`, docs/mcp.md). Throws on a call with another count of fields or a
   name that is not a literal."
  [root]
  (let [path "crates/automation/src/mcp.rs"]
    (vec (for [{parts :fields} (rm/calls (rm/code (slurp (io/file root path))) "tool")]
           (if (and (= 4 (count parts)) (rm/string-lit? (first parts)))
             {:name (rm/rust-str (nth parts 0)) :description (rm/rust-str (nth parts 1))
              :input-schema-source (nth parts 2) :required-source (nth parts 3) :source path}
             (throw (ex-info (str "Unknown tool declaration in " path ": " (first parts))
                             {:source path :fields parts})))))))

(def control-method-re
  "A control method: dotted (`ui.inspect`) or the bare `ping` both apps serve."
  #"^[a-z][A-Za-z]*(?:\.[A-Za-z]+)*$")

(defn cells
  "Cells of a markdown table row, splitting on `|` but not on an escaped `\\|`."
  [row]
  (mapv #(str/replace % "\\|" "|") (str/split row #"(?<!\\)\|")))

(defn control-where
  "MaterialCraft: methods of docs/control-protocol.md the running app answers: the rows of the
   `| Method | Where | What |` table whose Where is `all` or `app` (`headless` rows are only served
   by `materialcraft-cli serve`/`mcp`), and the table under `### Capture hooks`
   (crates/ui-egui/src/control_hooks.rs). A cell's backtick values are `method {params}`: the
   method is the first word."
  [root]
  (let [lines (str/split-lines (slurp (io/file root "docs/control-protocol.md")))
        table (fn [heading ls]
                (->> ls (drop-while #(not (str/starts-with? % heading)))
                     (drop 2) (take-while #(str/starts-with? % "|"))))
        methods (fn [cell] (->> (x/backtick-values cell)
                                (map #(first (str/split % #"[\s{]")))
                                (filter #(re-matches control-method-re %))))
        served (for [row (table "| Method | Where |" lines)
                     :let [[_ cell where] (cells row)]
                     :when (#{"all" "app"} (str/trim where))]
                 cell)
        hooks (->> lines (drop-while #(not= "### Capture hooks" %)) (table "| Method |") (map (comp second cells)))]
    (->> (concat served hooks) (mapcat methods) distinct sort vec)))

(defn control-first-cell
  "Methods in the first cell of every `| Method |` table of docs/control-protocol.md before the
   first heading matching `stop`, bare `ping` included (TextureCraft, SoundCraft)."
  [root stop]
  (let [lines (take-while #(not (re-find stop %))
                          (str/split-lines (slurp (io/file root "docs/control-protocol.md"))))]
    (loop [ls lines table? false out []]
      (if-let [l (first ls)]
        (cond
          (str/starts-with? l "| Method |") (recur (drop 2 ls) true out)
          (and table? (str/starts-with? l "|"))
          (recur (rest ls) true (into out (filter #(re-matches control-method-re %)
                                                  (x/backtick-values (second (cells l))))))
          :else (recur (rest ls) false out))
        (vec (sort (distinct out)))))))
