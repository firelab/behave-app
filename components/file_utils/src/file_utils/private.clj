(ns file-utils.private
  "Files and directories that only their owner can read: 0600 and 0700 on
  POSIX file systems. On others (Windows), permissions are left alone."
  (:import [java.io File]
           [java.nio.file FileSystems Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(defn- posix? []
  (contains? (.supportedFileAttributeViews (FileSystems/getDefault)) "posix"))

(defn- chmod! [^File f perms]
  (when (posix?)
    (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString perms))))

(defn posix-mode
  "The POSIX permissions of `f` as a string such as `rw-------`."
  [^File f]
  (PosixFilePermissions/toString
   (Files/getPosixFilePermissions (.toPath f) (make-array LinkOption 0))))

(defn owner-only!
  "Makes the file or directory `f` readable and writable by its owner alone.
  Returns `f`."
  ^File [^File f]
  (chmod! f (if (.isDirectory f) "rwx------" "rw-------"))
  f)

(defn ensure-private-dir!
  "Creates the directory `dir` if needed and makes it owner-only (0700).
  Returns `dir`."
  ^File [^File dir]
  (.mkdirs dir)
  (owner-only! dir))

(defn- owner-only-attrs []
  (if (posix?)
    (into-array FileAttribute [(PosixFilePermissions/asFileAttribute
                                (PosixFilePermissions/fromString "rw-------"))])
    (make-array FileAttribute 0)))

(defn private-temp-file!
  "A new, empty temp file that only its owner can read and write (0600), in
  `dir` (default: the system temp dir)."
  (^File [prefix suffix]
   (.toFile (Files/createTempFile prefix suffix (owner-only-attrs))))
  (^File [^File dir prefix suffix]
   (.toFile (Files/createTempFile (.toPath dir) prefix suffix (owner-only-attrs)))))
