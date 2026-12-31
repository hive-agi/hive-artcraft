(ns rust-macro
  "Strict reading of the Rust macros a Crafting App registers its engine commands with (`cmd!`,
   `query!`, `spec!`). The arms come from the macro's own `macro_rules!` definition in the tree that
   is read, never from a list kept here, so an arm upstream adds (LightCraft's `read`, DesignCraft's
   `on_document_change(..)`) is read without a change. What cannot be read stops the extraction with
   an ex-info that names the file: an arm the macro does not declare, a declared arm whose fields
   have another shape, a call with too few fields, an id that is neither a literal nor a `const`.
   Pure functions over source text."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Lexing

(def token
  "One lexical token that matters for nesting: a raw string, a string, a comment, a char literal, or
   (group 2) a delimiter or comma of code. A lifetime ('a) matches nothing and stays code."
  (re-pattern (str "(?s)(?<![A-Za-z0-9_])b?r(#*)\".*?\"\\1"
                   "|\"(?:[^\"\\\\]++|\\\\.)*+\""
                   "|//[^\\n]*+|/\\*.*?\\*/"
                   "|'(?:\\\\(?:u\\{[0-9a-fA-F]+\\}|x[0-9a-fA-F]{2}|.)|[^'\\\\])'"
                   "|([(\\[{)\\]},])")))

(defn close-delim
  "Index of the delimiter that closes the `(`, `[` or `{` just before `open`."
  [^String text open]
  (let [m (re-matcher token text)]
    (loop [at open depth 1]
      (when-not (.find m (int at))
        (throw (ex-info "Unclosed Rust invocation" {:at open})))
      (let [depth' (case (.group m 2) ("(" "[" "{") (inc depth) (")" "]" "}") (dec depth) depth)]
        (if (zero? depth') (.start m) (recur (.end m) depth'))))))

(defn fields
  "Split a call body on depth-0 commas, skipping strings, char literals and comments."
  [^String body]
  (let [m (re-matcher token body)]
    (loop [start 0 depth 0 out []]
      (if-not (.find m)
        (conj out (str/trim (subs body start)))
        (case (.group m 2)
          "," (if (zero? depth)
                (recur (.end m) depth (conj out (str/trim (subs body start (.start m)))))
                (recur start depth out))
          ("(" "[" "{") (recur start (inc depth) out)
          (")" "]" "}") (recur start (dec depth) out)
          (recur start depth out))))))

(defn string-lit? [s] (boolean (re-find #"^(?:r#*)?\"" (str s))))

(defn rust-str
  "The value of a Rust string literal (plain or raw); any other expression as its source text."
  [s]
  (if-let [[_ _ body] (re-matches #"(?s)r(#*)\"(.*)\"\1" s)]
    body
    (str (try (edn/read-string s) (catch Exception _ s)))))

(defn matches
  "[start end groups] of every match of `re` in `text`."
  [re text]
  (let [m (re-matcher re text)]
    (loop [out []]
      (if (.find m) (recur (conj out [(.start m) (.end m) (re-groups m)])) out))))

(defn call-re
  "A pattern for calls of the function `nm`, `suffix` (regex source) following its `(`. Path-qualified
   and struct-update (`..c(..)`) calls match; a method call, a longer name, a macro and the `fn`
   definition do not."
  ([nm] (call-re nm ""))
  ([nm suffix] (re-pattern (str "(?<![A-Za-z0-9_$!]|(?<!\\.)\\.)(?<!\\bfn )" (java.util.regex.Pattern/quote nm) "\\(" suffix))))

(defn calls
  "Every call of the function `nm` in `text`: {:start :end :body :fields}, `:end` being the index of
   its closing paren and `:fields` without the empty one a trailing comma leaves."
  [text nm]
  (vec (for [[start open] (matches (call-re nm) text)
             :let [close (close-delim text open)
                   body (subs text open close)
                   parts (fields body)]]
         {:start start :end close :body body
          :fields (cond-> parts (= "" (peek parts)) pop)})))

(defn code
  "`text` without `#[cfg(test)] mod x { .. }` bodies and without whole-line comments."
  [text]
  (let [text (str/replace text #"(?m)^[ \t]*//.*$" "")]
    (loop [text text]
      (if-let [[start end] (first (matches #"#\[cfg\(test\)\]\s*(?:#\[[^\]]*\]\s*)*(?:pub(?:\([^)]*\))?\s+)?mod\s+\w+\s*\{" text))]
        (recur (str (subs text 0 start) (subs text (inc (close-delim text end)))))
        text))))

(defn test-file?
  "Files that hold only tests: tests.rs, x_tests.rs, tests_x.rs, x.test.rs, anything under tests/."
  [path]
  (boolean (re-find #"(?:^|/)tests/|(?:^|[/_.])tests?\.rs$|(?:^|/)tests?_\w+\.rs$" path)))

;; ---------------------------------------------------------------------------
;; Macro definitions

(defn- split-arms
  "The `(pattern) => { body }` arms of a macro_rules! body."
  [^String body]
  (let [open-after (fn [i] (let [m (re-matcher token body)]
                             (loop [at i]
                               (when (.find m (int at))
                                 (if (#{"(" "[" "{"} (.group m 2)) (.end m) (recur (.end m)))))))]
    (loop [i 0 out []]
      (if-let [p (open-after i)]
        (let [pend (close-delim body p)
              b (open-after (inc pend))
              bend (close-delim body b)]
          (recur (inc bend) (conj out {:pattern (str/trim (subs body p pend)) :body (subs body b bend)})))
        out))))

(defn macro-defs
  "Every macro_rules! definition of `text`: {:name :start :end :arms}."
  [text]
  (for [[start end [_ nm]] (matches #"macro_rules!\s*(\w+)\s*[\{(\[]" text)
        :let [close (close-delim text end)]]
    {:name nm :start start :end close :arms (split-arms (subs text end close))}))

(defn arm
  "How a call selects one arm: {:word nil} for the plain arm, {:word \"read\"} for `cmd!(read ..)`,
   plus :args? when the word takes parentheses, {:internal true} for an `@` arm only the macro itself
   uses. What follows the word must be the registry's `n` fields or a `$($t:tt)*` that forwards them."
  [nm n pattern]
  (let [[_ word] (re-find #"^([A-Za-z_]\w*)" pattern)
        after (if word (subs pattern (count word)) pattern)
        args? (boolean (and word (str/starts-with? after "(")))
        after (if args? (subs after (inc (close-delim after 1))) after)]
    (cond
      (str/starts-with? pattern "@") {:internal true}
      (not (str/starts-with? (str/trim after) "$"))
      (throw (ex-info (str "Unknown arm of " nm "!: " pattern) {:macro nm :pattern pattern}))
      (or (re-find #"\$\(\$\w+:tt\)\*" after) (= n (count (fields after)))) {:word word :args? args?}
      :else (throw (ex-info (str "Arm of " nm "! without the " n " registry fields: " pattern)
                            {:macro nm :pattern pattern :fields n})))))

(defn arms
  "The arms callers can use, as {word arm}, read from the definition of `nm` in `files`
   ([[path text] ..]); nil when no file defines it."
  [files nm n]
  (some->> (seq (for [[_ text] files :when (re-find (re-pattern (str "macro_rules!\\s*" nm "\\b")) text)
                      d (macro-defs text) :when (= nm (:name d))
                      {:keys [pattern]} (:arms d)]
                  (arm nm n pattern)))
           (remove :internal)
           (into {} (map (juxt :word identity)))))

;; ---------------------------------------------------------------------------
;; Call sites

(defn consts
  "`const NAME: &str = \"..\";` values of `text`; a name given two values is left out."
  [text]
  (->> (re-seq #"const\s+([A-Z][A-Z0-9_]*)\s*:\s*&(?:'static\s+)?str\s*=\s*(\"(?:[^\"\\]|\\.)*\")\s*;" text)
       (map (fn [[_ nm v]] [nm v])) distinct (group-by first)
       (keep (fn [[nm vs]] (when (= 1 (count vs)) (first vs)))) (into {})))

(defn sites
  "Bodies of the `nm!(..)` calls in `text`, path-qualified (`crate::query!(..)`) and struct-update
   (`CommandSpec { .., ..cmd!(..) }`) ones included, outside every macro_rules! definition (those
   are templates, not commands)."
  [text nm]
  (let [ranges (map (juxt :start :end) (macro-defs text))]
    (for [[start end] (matches (re-pattern (str "(?<![A-Za-z0-9_])" nm "!\\s*[(\\[{]")) text)
          :when (not-any? (fn [[s e]] (< s start e)) ranges)]
      (subs text end (close-delim text end)))))

(defn call-fields
  "The registry fields of one call body with its arm removed, the id (a literal, a `const` of
   `consts`, or with `var?` a macro variable) first. Throws ex-info for anything else."
  [{:keys [macro arms n consts source var?]} body]
  (let [fail (fn [why] (throw (ex-info (str why " in " source ": " macro "!("
                                            (subs body 0 (min 90 (count body))) " ..")
                                       {:macro macro :source source :arms (vec (keep key arms))})))
        id? (fn [s] (or (string-lit? s) (and var? (str/starts-with? s "$"))))
        body (str/replace body #"^(?:\s+|//[^\n]*\n|(?s:/\*.*?\*/))+" "")
        [_ word] (re-find #"^([A-Za-z_]\w*)" body)
        {:keys [args?] :as a} (when-not (id? body) (get arms word))
        const (when-not a (get consts word))
        rst (cond (id? body) (if (contains? arms nil) body (fail "Call without an arm the macro declares"))
                  a (let [r (subs body (count word))]
                      (str/triml (if args? (subs r (inc (close-delim r (inc (str/index-of r "("))))) r)))
                  const (str const (subs body (count word)))
                  :else (fail "Unknown macro arm or command id"))
        parts (fields rst)
        parts (cond-> parts (= "" (peek parts)) pop)]
    (when-not (id? (str (first parts))) (fail "Command id is not a string literal"))
    (when (< (count parts) n) (fail (str "Fewer than " n " fields")))
    parts))

(defn registered
  "The commands of every `macro!(..)` call in `files` ([[path text] ..], text already through
   `code`) as {:id :label :params :source}, params being field `params`."
  [files macro n params]
  (let [declared (arms files macro n)]
    (vec (for [[path text] files
               :when (str/includes? text (str macro "!"))
               :let [ctx {:macro macro :arms declared :n n :consts (consts text) :source path}]
               body (sites text macro)
               :let [parts (call-fields ctx body)]]
           {:id (rust-str (parts 0)) :label (rust-str (parts 1)) :params (rust-str (parts params))
            :source path}))))

(defn wrapped
  "The commands of the wrapper macros of `files`: a macro whose one arm calls `macro!` with its own
   variables, as LightCraft's perspective_mode!. A wrapper with several arms is refused."
  [files macro n params]
  (let [declared (arms files macro n)]
    (vec (for [[_ text] files
               d (macro-defs text)
               :when (and (not= macro (:name d)) (some #(str/includes? (:body %) (str macro "!(")) (:arms d)))
               :let [nm (:name d)
                     [{:keys [pattern body]} & more] (:arms d)
                     _ (when more (throw (ex-info (str "Wrapper macro " nm "! has several arms") {:macro nm})))
                     [_ end] (first (matches (re-pattern (str macro "!\\(")) body))
                     template (call-fields {:macro macro :arms declared :n n :var? true :source (str nm "!")}
                                           (subs body end (close-delim body end)))
                     names (map #(second (re-find #"^\$(\w+):" %)) (fields pattern))]
               [path text] files
               call (sites text nm)
               :let [bound (zipmap names (fields call))
                     value (fn [f] (rust-str (if-let [[_ v] (re-matches #"\$(\w+)" f)] (get bound v f) f)))
                     id (value (template 0))]]
           (if (str/starts-with? id "$")
             (throw (ex-info (str "Unbound id of " nm "! in " path) {:macro nm :source path}))
             {:id id :label (value (template 1)) :params (value (template params)) :source path})))))

(defn literals
  "The commands written as `CommandSpec { id: \"..\", label: .., params: .., .. }` outside macros."
  [files]
  (vec (for [[path text] files
             :when (str/includes? text "CommandSpec")
             :let [ranges (map (juxt :start :end) (macro-defs text))]
             [start end] (matches #"CommandSpec\s*\{(?=\s*id:)" text)
             :when (not-any? (fn [[s e]] (< s start e)) ranges)
             :let [kv (into {} (keep #(some->> (re-matches #"(?s)([a-z_]+)\s*:\s*(.*)" %) rest vec))
                            (fields (subs text end (close-delim text end))))
                   known (consts text)
                   value (fn [k] (let [v (get kv k "\"\"")] (rust-str (get known v v))))]]
         (if (string-lit? (get known (kv "id") (kv "id")))
           {:id (value "id") :label (value "label") :params (value "params") :source path}
           (throw (ex-info (str "CommandSpec whose id is not a string literal in " path) {:source path}))))))
