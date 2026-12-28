(ns hive-artcraft.rust-macro-test
  "dev/rust_macro reads the arms of a registry macro from its own definition and never drops a
   command in silence: what it cannot read is an error that names the file."
  (:require [clojure.test :refer [deftest is testing]]
            [rust-macro :as rm]
            [artcraft-extract :as x]
            [extract-pdfcraft :as pdf]))

(def seven "$id:literal, $label:literal, [$($m:literal),*], $sc:expr, $params:literal, $en:expr, $run:expr")

(defn definition [& arms]
  (str "macro_rules! cmd {" (apply str (map #(str " (" % ") => { CommandSpec { id: $id } };") arms)) " }"))

(def all-arms
  (definition seven (str "query " seven) (str "noundo " seven) (str "read " seven)
    (str "on_document_change($noop:expr) " seven)))

(defn command [head] (str "cmd!(" head ", \"L\", [\"M\"], None, \"{}\", always, |s, p| run(s, p))"))

(defn ids [macro text]
  (map :id (rm/registered [["cmd.rs" macro] ["x.rs" text]] "cmd" 7 4)))

(deftest every-declared-arm-is-read
  (is (= ["a.plain" "a.query" "a.noundo" "a.read" "a.change"]
         (ids all-arms (str (command "\"a.plain\"") (command "query \"a.query\"") (command "noundo\n  \"a.noundo\"")
                            (command "read \"a.read\"") (command "on_document_change(|_, _| None) \"a.change\"")))))
  (testing "path-qualified and struct-update calls, a comment first, an id held in a const"
    (is (= ["b.path" "b.update" "b.comment" "b.const"]
           (ids all-arms (str "const CMD: &str = \"b.const\"; crate::" (command "\"b.path\"")
                              " CommandSpec { read_only: true, .." (command "\"b.update\"") " }"
                              (command "// why\n \"b.comment\"") (command "CMD"))))))
  (testing "SoundCraft forwards its arms to an internal @spec arm"
    (is (= ["c.view" "c.plain"]
           (ids (definition "view $($t:tt)*" (str "@spec $j:literal; " seven) "$id:literal, $($t:tt)*")
                (str (command "view \"c.view\"") (command "\"c.plain\"")))))))

(deftest what-cannot-be-read-is-an-error
  (testing "an arm the macro does not declare"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown macro arm.*x\.rs"
                          (ids (definition seven) (command "read \"a.read\"")))))
  (testing "a declared arm with another shape"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without the 7 registry fields"
                          (ids (definition seven "short $id:literal, $run:expr") (command "\"a.b\"")))))
  (testing "an id that is an expression"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown macro arm or command id"
                          (ids all-arms (command "make_id()")))))
  (testing "too few fields"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Fewer than 7"
                          (ids all-arms "cmd!(\"a.b\", \"L\")"))))
  (testing "a call with no macro definition in the tree"
    (is (thrown? clojure.lang.ExceptionInfo (ids "" (command "\"a.b\""))))))

(deftest wrappers-and-literals-are-read
  (let [wrapper (str "macro_rules! mode { ($id:literal, $label:literal, $m:ident) => {"
                     " cmd!($id, $label, [], None, \"{p}\", always, |s, _| set(s, Mode::$m)) }; }"
                     " mode!(\"m.auto\", \"Auto\", Auto), mode!(\"m.off\", \"Off\", Off)")]
    (is (= [{:id "m.auto" :label "Auto" :params "{p}" :source "x.rs"}
            {:id "m.off" :label "Off" :params "{p}" :source "x.rs"}]
           (rm/wrapped [["cmd.rs" all-arms] ["x.rs" wrapper]] "cmd" 7 4))))
  (is (= [{:id "t.compose" :label "Compose" :params "{text}" :source "x.rs"}]
         (rm/literals [["x.rs" "vec![CommandSpec { id: \"t.compose\", label: \"Compose\", params: \"{text}\", run: f }]"]]))))

(deftest test-code-registers-nothing
  (is (= "a  b" (rm/code "a #[cfg(test)] mod tests { cmd!(\"t.x\") } b")))
  (is (= [true true true true false false]
         (map rm/test-file? ["a/tests.rs" "a/x_tests.rs" "a/tests/y.rs" "a/m.test.rs" "a/latest.rs" "a/contest.rs"]))))

(deftest library-method-tables
  (is (= {"input_method" ["ui.click" "ui.key"] "pick_method" ["ui.pick"] "window_method" ["ui.window"]}
         (pdf/method-tables
          [["s.rs" "pub fn input_method(method: &str) -> Option<R> { Some(match method { \"ui.click\" => a(), \"ui.key\" => b(\"ui.other\"), _ => return None }) }"]
           ["f.rs" "pub fn pick_method(m: &str) -> O { (method == \"ui.pick\").then(|| pick()) }"]
           ["w.rs" "pub fn window_method(m: &str) -> O { if method != \"ui.window\" { return None; } run() }"]]))))

(deftest tool-names-from-the-library
  (is (= "agent_folders" (x/library-names "FOLDERS_TOOL")))
  (is (= [["\"open\"" "\"Open\""] ["agents::FOLDERS_TOOL" "\"Folders\""]]
         (map #(take 2 (:fields %))
              (rm/calls "fn tool(name: &str) {} v.push(tool(\"open\", \"Open\",)); x.tool(1); call_tool(2); tool(agents::FOLDERS_TOOL, \"Folders\")" "tool")))))
