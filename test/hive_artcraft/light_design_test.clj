(ns hive-artcraft.light-design-test
  "LightCraft (7980) and DesignCraft (7981): :native :port modules served from catalogs that
   dev/extract_<app>.clj derives from the reference clones. Never starts either app."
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
            [artcraft-extract :as x]))

(def apps
  {"lightcraft" {:port 7980 :env "LIGHTCRAFT_CONTROL_PORT"
                 :revision "3fce8cc399e982319f362c7d819221fd1b379562"
                 :counts {:engine 486 :mcp 27 :control 32}
                 :clone "../clones-ref/lightcraft"}
   "designcraft" {:port 7981 :env "DESIGNCRAFT_CONTROL_PORT"
                  :revision "e5000ffe675b4e0fc1b992e2ae81367c9e4034f3"
                  :counts {:engine 612 :mcp 27 :control 31}
                  :clone "../clones-ref/designcraft"}})

(defn module [id] (get-in (registry/load-registry) [:ok :by-id id]))

(defn running []
  (doto (addon/addon-ctor {:getenv (constantly nil)}) (protocol/initialize! {})))

(defn handler [instance]
  (fn [args] (let [{:keys [mounted order]} @(:state instance)] (addon/dispatch (or mounted {}) (or order []) args))))

(defn read-text [result] (edn/read-string (-> result :content first :text)))

(defn overview [id]
  (let [instance (running)]
    (try (read-text ((handler instance) {"app" id "command" "catalog"}))
         (finally (protocol/shutdown! instance)))))

(deftest modules-follow-the-contract
  (doseq [[id {:keys [port env]}] apps]
    (testing id
      (let [mod (module id)]
        (is (= {:ok mod} (schema/validate-module mod)))
        (is (= [:native :port port env (str "hive_artcraft/catalogs/" id ".edn")]
               ((juxt :app/kind :app/transport :app/default-port :app/port-env :app/catalog-resource) mod)))))))

(deftest catalogs-are-valid-and-pinned
  (doseq [[id {:keys [revision counts]}] apps]
    (testing id
      (let [{:keys [ok]} (service/load-catalog (module id))]
        (is (m/validate schema/Catalog ok))
        (is (= revision (:reference-revision ok)))
        (is (= counts (update-vals (select-keys ok [:engine :mcp :control]) count)))
        (is (apply distinct? (map :id (:engine ok))))
        (is (every? string? (map :params (:engine ok))))
        (is (some #{"engine.execute"} (:control ok)))))))

(deftest commands-of-every-macro-arm-are-in-the-catalogs
  (let [ids (fn [id] (set (map :id (:engine (:ok (service/load-catalog (module id)))))))]
    (testing "designcraft: `noundo` (rulers.rs), `on_document_change(..)`"
      (is (seq (filter #(= "crates/engine/src/cmd/rulers.rs" (:source %))
                       (:engine (:ok (service/load-catalog (module "designcraft")))))))
      (is (every? (ids "designcraft") ["links.relinkFolder" "layout.numberingOptions"])))
    (testing "lightcraft: `read`, the perspective_mode! wrapper, `CommandSpec { .., ..cmd!(..) }`"
      (is (every? (ids "lightcraft") ["catalog.query" "library.state" "develop.get" "photo.waveform"
                                      "geometry.upright.auto" "photo.rate"])))))

(deftest catalogs-reproduce-from-the-clones
  (let [present (filter (fn [[_ {:keys [clone]}]] (.isDirectory (io/file clone))) apps)]
    (if (empty? present)
      (is (empty? present) "no reference clone checked out: reproduction skipped")
      (doseq [[id {:keys [clone]}] present]
        (testing id
          (is (= (edn/read-string (slurp (io/resource (str "hive_artcraft/catalogs/" id ".edn"))))
                 (x/extract clone))))))))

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

(deftest-golden lightcraft-catalog-overview "test/golden/lightcraft-catalog.edn"
  (overview "lightcraft"))

(deftest-golden designcraft-catalog-overview "test/golden/designcraft-catalog.edn"
  (overview "designcraft"))

(deftest-golden light-design-control-vocabulary "test/golden/light-design-control.edn"
  (into (sorted-map)
        (for [id (keys apps)]
          [id (:control (:ok (service/load-catalog (module id))))])))

(deftest-golden light-design-doctor "test/golden/light-design-doctor.edn"
  (let [instance (running)]
    (try (into (sorted-map)
               (for [id (keys apps)]
                 [id (read-text ((handler instance) {"app" id "command" "doctor"}))]))
         (finally (protocol/shutdown! instance)))))
