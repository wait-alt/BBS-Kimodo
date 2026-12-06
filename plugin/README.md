# BBS Kimodo - Star Bridge

Fabric 1.20.1 client extension for the local BBS FS 2.7 addon API.
Version 0.2.1 adds inference dependency diagnostics before submitting a task.
In-game generation requests, task status, cancellation and logs accompany
validated Star 3.6 FK motion import into actor bone tracks.
Empty and appearance/placement tracks are preserved; conflicts report the track address.

See `../README.md` for installation, limitations and bridge commands,
and `../DEVELOPMENT_PROGRESS.md` for current progress and planned work.

Build: `./gradlew :fabric:build` with JDK 17/21 and the local BBS compiled classes.
Override the BBS source location with `-Pbbs_source=<absolute-source-directory>`.
Only `fabric/build/libs/bbs-kimodo-fabric-0.2.1.jar` is the installable remapped artifact.
The Forge/common directories are retained build scaffolding; Forge integration is not implemented.
