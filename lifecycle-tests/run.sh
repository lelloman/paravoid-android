#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d /tmp/paravoid-lifecycle-classes.XXXXXX)
trap 'rm -rf "$out"' EXIT
javac --release 11 -d "$out" paravoid-contract/src/main/java/com/lelloman/paravoidandroid/contract/*.java paravoid-runtime/src/main/java/com/lelloman/paravoidandroid/runtime/lifecycle/*.java paravoid-runtime/src/main/java/com/lelloman/paravoidandroid/runtime/RestartProcessGate.java lifecycle-tests/*.java
java -cp "$out" com.lelloman.paravoidandroid.runtime.RestartProcessGateTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.StorageTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.BootstrapTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.AdmissionTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.InstalledAuthorityTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.SelectionTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.LifecycleTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.RecoveryControlTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.TrialEvidenceTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.EmbeddedFloorTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.PublicationTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.SpaceAdmissionTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.RelaunchTest
java -cp "$out" com.lelloman.paravoidandroid.runtime.lifecycle.StampTest
