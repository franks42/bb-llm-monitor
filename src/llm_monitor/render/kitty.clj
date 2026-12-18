(ns llm-monitor.render.kitty
  "Optional charts via the kitty graphics protocol (libghostty terminals such
  as Rex and Ghostty support it). Charts are drawn into a transparent RGBA
  canvas here, zlib-compressed and sent in 4 KB base64 chunks; no image
  library needed. Detection and fallback live in render.tty."
  (:require [clojure.string :as str])
  (:import [java.util Base64]
           [java.util.zip Deflater]))

;; --- detection

(def query
  "Graphics query, cell-size report request, then DA1 as a sentinel: every
  terminal answers DA1, so a graphics OK arriving first means supported."
  "\u001b_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\u001b\\\u001b[16t\u001b[c")

(defn parse-reply
  "{:kitty? bool :cell-w px :cell-h px} from the terminal's answer to query."
  [s]
  (let [ok (str/index-of s "_Gi=31;OK")
        da (str/index-of s "[?")
        [_ h w] (re-find #"\[6;(\d+);(\d+)t" s)]
    {:kitty? (boolean (and ok (or (nil? da) (< ok da))))
     :cell-w (or (some-> w parse-long) 8)
     :cell-h (or (some-> h parse-long) 16)}))

;; --- canvas

(defn canvas [w h] {:w w :h h :px (byte-array (* w h 4))})

(defn- blend! [{:keys [w h ^bytes px]} x y [r g b a]]
  (when (and (< -1 x w) (< -1 y h))
    (let [i (* 4 (+ x (* y w)))
          old-a (bit-and (aget px (+ i 3)) 0xff)]
      (when (>= a old-a)
        (aset px i (unchecked-byte r))
        (aset px (+ i 1) (unchecked-byte g))
        (aset px (+ i 2) (unchecked-byte b))
        (aset px (+ i 3) (unchecked-byte a))))))

(defn- line! [c x0 y0 x1 y1 color]
  ;; Bresenham, 2 px thick (also draws the pixel below)
  (let [dx (Math/abs (int (- x1 x0))) dy (- (Math/abs (int (- y1 y0))))
        sx (if (< x0 x1) 1 -1) sy (if (< y0 y1) 1 -1)]
    (loop [x x0 y y0 err (+ dx dy)]
      (blend! c x y color)
      (blend! c x (inc y) color)
      (when-not (and (= x x1) (= y y1))
        (let [e2 (* 2 err)]
          (recur (if (>= e2 dy) (+ x sx) x)
                 (if (<= e2 dx) (+ y sy) y)
                 (cond-> err (>= e2 dy) (+ dy) (<= e2 dx) (+ dx))))))))

(defn series!
  "Draw values xs (nil = gap) right-aligned, scaled to 0..mx, as a line with
  a faint fill underneath (fill-alpha, default 60). color is [r g b]."
  [{:keys [w h] :as c} xs mx [r g b] & {:keys [fill-alpha] :or {fill-alpha 60}}]
  (let [xs (vec (take-last w xs))
        n (count xs)
        x-of (fn [i] (+ (- w n) i))
        y-of (fn [v] (- (dec h) (int (* (dec (- h 2)) (/ (min (double v) mx) (max mx 1e-9))))))]
    (doseq [i (range n) :let [v (nth xs i)] :when (number? v)]
      (let [x (x-of i) y (y-of v)]
        (doseq [yy (range (inc y) h)] (blend! c x yy [r g b fill-alpha]))
        (when-let [pv (when (pos? i) (nth xs (dec i)))]
          (when (number? pv) (line! c (x-of (dec i)) (y-of pv) x y [r g b 255])))
        (blend! c x y [r g b 255])))
    c))

(defn baseline!
  ([c] (baseline! c [128 128 128]))
  ([{:keys [w h] :as c} [r g b]]
   (doseq [x (range w)] (blend! c x (dec h) [r g b 160]))
   c))

;; --- transmit

(defn- deflate ^bytes [^bytes bs]
  (let [d (Deflater. 6) out (java.io.ByteArrayOutputStream.) buf (byte-array 8192)]
    (.setInput d bs) (.finish d)
    (while (not (.finished d))
      (.write out buf 0 (.deflate d buf)))
    (.end d)
    (.toByteArray out)))

(defn place
  "Escape string that (re)transmits canvas c as image id and shows it at the
  cursor scaled to cols x rows cells, without moving the cursor. quiet? = q=2
  (no replies); tests use q=0 to see the terminal's OK."
  [{:keys [w h px]} id cols rows & {:keys [quiet?] :or {quiet? true}}]
  (let [data (.encodeToString (Base64/getEncoder) (deflate px))
        chunks (map #(apply str %) (partition-all 4096 data))
        n (count chunks)]
    (apply str
           (map-indexed
            (fn [i chunk]
              (let [more (if (< i (dec n)) 1 0)]
                (if (zero? i)
                  (str "\u001b_Ga=T,f=32,o=z,s=" w ",v=" h ",i=" id ",p=1,c=" cols ",r=" rows
                       ",C=1,q=" (if quiet? 2 0) ",m=" more ";" chunk "\u001b\\")
                  (str "\u001b_Gm=" more ";" chunk "\u001b\\"))))
            chunks))))

(def delete-all "\u001b_Ga=d,d=A,q=2\u001b\\")

(defn delete-id
  "Escape that deletes image id and its placements (and frees its data)."
  [id]
  (str "\u001b_Ga=d,d=I,i=" id ",q=2\u001b\\"))

(defn checksum
  "CRC32 of the canvas pixels: equal pixels → equal checksum."
  [{:keys [^bytes px]}]
  (let [crc (java.util.zip.CRC32.)] (.update crc px) (.getValue crc)))

;; --- PNG export (for tests / looking at a chart outside a terminal)

(defn png-bytes
  "Minimal PNG encoder for an RGBA canvas."
  ^bytes [{:keys [w h ^bytes px]}]
  (let [raw (java.io.ByteArrayOutputStream.)
        _ (doseq [y (range h)]
            (.write raw 0)
            (.write raw px (* y w 4) (* w 4)))
        out (java.io.ByteArrayOutputStream.)
        u32 (fn [^java.io.OutputStream o n] (doseq [s [24 16 8 0]] (.write o (bit-and (bit-shift-right n s) 0xff))))
        chunk (fn [^String typ ^bytes data]
                (let [crc (java.util.zip.CRC32.) tb (.getBytes typ "US-ASCII")]
                  (u32 out (alength data))
                  (.write out tb) (.write out data)
                  (.update crc tb) (.update crc data)
                  (u32 out (.getValue crc))))
        ihdr (java.io.ByteArrayOutputStream.)]
    (.write out (byte-array (map unchecked-byte [137 80 78 71 13 10 26 10])))
    (u32 ihdr w) (u32 ihdr h)
    (.write ihdr (byte-array [8 6 0 0 0]))
    (chunk "IHDR" (.toByteArray ihdr))
    (chunk "IDAT" (deflate (.toByteArray raw)))
    (chunk "IEND" (byte-array 0))
    (.toByteArray out)))
