(ns hive-artcraft.film-effect-test
  "FilmCraft (9876) and EffectCraft (9877): :native :port modules served from catalogs that
   dev/extract_<app>.clj derives from the reference clones. The static extractor parses cmd!
   and query! only; every other command-building site is listed under :unexpanded and is
   surfaced by catalog and doctor. Never starts either app."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [malli.core :as m]
            [hive-test.golden :refer [deftest-golden]]
            [hive-addon.protocol :as protocol]
            [hive-artcraft.addon :as addon]
            [hive-artcraft.registry :as registry]
            [hive-artcraft.schema :as schema]
            [hive-artcraft.service :as service]
            [film-effect-extract :as fe]
            [extract-filmcraft :as film]
            [extract-effectcraft :as effect]))

(def apps
  {"filmcraft" {:port 9876 :env "FILMCRAFT_CONTROL_PORT"
                :revision "b2853f13f27f3bafdaf96666f9c5f121bf98f7df"
                :counts {:engine 193 :mcp 17 :control 24 :unexpanded 516}
                :clone "../clones-ref/filmcraft" :extract film/extract
                :wrappers #{"align_cmd!" "arrange_cmd!" "label_cmd!" "spec()" "CommandSpec {}"
                            "camera_keys!" "query()" "sc!" "tt!" "c()" "q()"}}
   "effectcraft" {:port 9877 :env "EFFECTCRAFT_CONTROL_PORT"
                  :revision "f34b176a0ced3c852ecc5be9addffcfdbbdc1573"
                  :counts {:engine 705 :mcp 37 :control 24 :unexpanded 86}
                  :clone "../clones-ref/effectcraft" :extract effect/extract
                  :wrappers #{"style_cmd!" "view_cmd!" "fe!" "res!" "CommandSpec {}"
                              "chan!" "fast!" "spec()"}}})

(defn module [id] (get-in (registry/load-registry) [:ok :by-id id]))

(defn catalog-of [id] (:ok (service/load-catalog (module id))))

(defn running []
  (doto (addon/addon-ctor {:getenv (constantly nil)}) (protocol/initialize! {})))

(defn handler [instance]
  (fn [args] (let [{:keys [mounted order]} @(:state instance)] (addon/dispatch (or mounted {}) (or order []) args))))

(defn read-text [result] (edn/read-string (-> result :content first :text)))

(defn ask [args]
  (let [instance (running)]
    (try (read-text ((handler instance) args))
         (finally (protocol/shutdown! instance)))))

(deftest modules-follow-the-contract
  (doseq [[id {:keys [port env]}] apps]
    (testing id
      (let [mod (module id)]
        (is (= {:ok mod} (schema/validate-module mod)))
        (is (= [:native :port port env (str "hive_artcraft/catalogs/" id ".edn")]
               ((juxt :app/kind :app/transport :app/default-port :app/port-env :app/catalog-resource) mod)))))))

(deftest catalogs-are-valid-pinned-and-honest
  (doseq [[id {:keys [revision counts wrappers]}] apps]
    (testing id
      (let [c (catalog-of id)]
        (is (m/validate schema/Catalog c))
        (is (= revision (:reference-revision c)))
        (is (= counts (-> (update-vals (select-keys c [:engine :mcp :control]) count)
                          (assoc :unexpanded (reduce + (map :count (:unexpanded c)))))))
        (is (apply distinct? (map :id (:engine c))))
        (is (every? string? (map :params (:engine c))))
        (is (some #{"engine.execute"} (:control c)))
        (is (every? string? (map :name (:mcp c))))
        (testing "named wrapper macros are reported, never silently dropped"
          (is (every? (set (map :macro (:unexpanded c))) wrappers)))))))

(deftest effectcraft-vector-shortcut-arm-is-extracted
  (let [macro (str "macro_rules! cmd { ($id:literal, $label:literal, [$($m:literal),*], [$sc:literal, $($alt:literal),+], $params:literal, $en:expr, $run:expr) => { x }; }"
                   " macro_rules! query { ($id:literal, $label:literal, $params:literal, $run:expr) => { x }; }")
        t (str "cmd!(\"time.next\", \"Next\", [\"Edit\"], [\"PageDown\", \"Cmd+ArrowRight\"], \"{}\", has_comp, |s, p| next(s, p)),"
               " crate::query!(\"puppet.info\", \"Info\", \"{layer?}\", info)")]
    (is (= [{:id "time.next" :label "Next" :params "{}" :source "x.rs"}
            {:id "puppet.info" :label "Info" :params "{layer?}" :source "x.rs"}]
           (fe/engine-entries [["cmd.rs" macro] ["x.rs" t]])))))

(deftest catalogs-reproduce-from-the-clones
  (let [present (filter (fn [[_ {:keys [clone]}]] (.isDirectory (io/file clone))) apps)]
    (if (empty? present)
      (is (empty? present) "no reference clone checked out: reproduction skipped")
      (doseq [[id {:keys [clone extract]}] present]
        (testing id
          (is (= (edn/read-string (slurp (io/resource (str "hive_artcraft/catalogs/" id ".edn"))))
                 (extract clone))))))))

(deftest apps-port-resolution
  (doseq [[id {:keys [port env]}] apps]
    (is (= {:port port :source :default} (registry/resolve-port (module id) {} {})))
    (is (= {:port 9100 :source :env} (registry/resolve-port (module id) {} {env "9100"})))
    (is (= {:port 9200 :source :config} (registry/resolve-port (module id) {:control-port 9200} {env "9100"})))))

(deftest calls-without-a-running-app-refuse
  (let [h (handler (running))]
    (doseq [id (keys apps)]
      (is (:isError (h {"app" id "command" "call" "engine_command" "no.such.command"})))
      (is (:isError (h {"app" id "command" "control" "method" "app.format-disk"}))))))

(deftest-golden film-effect-catalog-overview "test/golden/film-effect-catalog.edn"
  (into (sorted-map) (for [id (keys apps)] [id (ask {"app" id "command" "catalog"})])))

(deftest-golden film-effect-unexpanded "test/golden/film-effect-unexpanded.edn"
  (into (sorted-map) (for [id (keys apps)] [id (ask {"app" id "command" "catalog" "query" "unexpanded"})])))

(deftest-golden film-effect-control-vocabulary "test/golden/film-effect-control.edn"
  (into (sorted-map) (for [id (keys apps)] [id (:control (catalog-of id))])))

(deftest-golden film-effect-doctor "test/golden/film-effect-doctor.edn"
  (into (sorted-map) (for [id (keys apps)] [id (ask {"app" id "command" "doctor"})])))
