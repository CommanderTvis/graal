# Memory of the Image Builder

Tools to measure where the native-image builder keeps its memory, and the results for the options that reduce it.

## Options

| Option | Effect |
|---|---|
| `-H:+SpillEncodedGraphs` | Keeps the encoded graphs of methods (parsed, analyzed, and compilation graphs) in files in the temporary build directory instead of in the Java heap |
| `-H:+ReleaseCompilationDebugInfoEarly` | Releases the frames of the infopoints of a compilation as soon as its run-time metadata is recorded |
| `-H:+PrintSpillEncodedGraphsStatistics` | Prints how many graphs were written and read, and which objects of written graphs stayed in the heap |

In this fork, both memory options are on by default in every build; `-H:-SpillEncodedGraphs` and `-H:-ReleaseCompilationDebugInfoEarly` turn them off.
Use `-J-XX:SoftRefLRUPolicyMSPerMB=0`, as _build-native.py_ does: graphs that are read repeatedly stay reachable through soft references.

## Proxy Image

_proxy/Hello.java_ is built with `-H:+RuntimeClassLoading -H:Preserve=module=java.base,module=java.management -H:+GraalJITCompileAtRuntime` and the collector settings of _build-native.py_.
It then loads _proxy/plugin/Plugin.java_, which the builder never saw, and runs it interpreted and compiled.
The build has 46,800 types and 194,000 methods.
Scaled by the number of methods (4.7), its class histogram at the end of the analysis matches the one of the IDE build class by class.

## Results

Linux x64, 4 CPUs, 16 GB, zram swap on (not used by any run).
Live heap is what a forced full collection leaves, sampled every 8 seconds.

| Point of the build | Baseline | Both options |
|---|---|---|
| End of analysis, largest | 3417 MB | 2763 MB |
| Before compilation | 2352 MB | 1904 MB |
| End of compilation | about 3250 MB | 2866 MB |
| Laying out methods | 3378 MB | 3063 MB |
| Largest of the build | 3417 MB | 3063 MB |

| Run without sampling | Baseline | Both options |
|---|---|---|
| `-Xmx4g` | Fails after 773 s with `OutOfMemoryError`, 196 full collections | 377 s, 17 full collections, peak RSS 4.92 GiB |
| `-Xmx3500m` | Not run | 1077 s, 252 full collections, peak RSS 4.56 GiB |
| `-Xmx12g` | 454 s, peak RSS 8.67 GiB | Not run |

## Measure

```shell
javac -d classes proxy/Hello.java
javac -d plugin-classes proxy/plugin/Plugin.java
python3 measure.py NAME --sample 8 --xmx 12g -- -cp classes <options> -o hello Hello
```

_measure.py_ writes the build log, the collector log, a class histogram for each sample, and _result.json_ to _out/NAME/_.

_diag/MemDiag.java_ is a build feature that attributes the live objects to their owners at four points of the build.
Compile it against the builder with `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`, add it to the class path, and build with `--features=diag.MemDiag -J--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED -J-Dmemdiag.out=<directory>`.
It needs about 1.5 GB of heap for itself.

## Preserving JDK Modules

_jdk-modules.sh_ builds the reproducer of _../rcl-repro/_, which uses Swing and data transfer, with run-time class loading, the just-in-time compiler, and the collector settings of _build-native.py_, in four variants:

- `base`: `-H:Preserve=module=java.base,module=java.management`, as the IDE image
- `desktop`: `base`, `java.desktop`, and `java.datatransfer`
- `more`: `desktop`, `java.xml`, `java.logging`, `java.prefs`, `java.naming`, `java.net.http`, `java.sql`, `java.scripting`, `jdk.unsupported`, `jdk.httpserver`, and `jdk.zipfs`
- `bodies`: `base` with `-H:+JDKBodiesFromClassFile`, which runs JDK method bodies from the class files of `java.home` instead

Linux x64, 4 CPUs, 16 GB, `-Xmx8g`, `--parallelism=4`.
Live heap is the largest that a forced full collection left, sampled every 15 seconds.
Time and the largest heap after the collector's own full collections are from a second build without sampling and with nothing else running.
Peak RSS mostly shows how far the collector grew the heap toward `-Xmx8g`, so it says little about the need.

| Variant | Live heap | After own full collections | Peak RSS | Executable | Build time |
|---|---|---|---|---|---|
| `base` | 3289 MB | 2328 MB | 8.27 GiB | 268.6 MiB | 449 s |
| `bodies` | 3357 MB (+2%) | 2353 MB | 8.66 GiB | 272.1 MiB (+1%) | 451 s |
| `desktop` | 3870 MB (+18%) | 2889 MB | 8.89 GiB | 321.5 MiB (+20%) | 529 s |
| `more` | 4333 MB (+32%) | 3449 MB | 8.94 GiB | 368.4 MiB (+37%) | 609 s |

`desktop` adds 36,000 compiled methods and 650,000 objects in the image heap to `base`, `bodies` adds 2,700 and 27,000.
With `bodies`, the build log reports 14,062 JDK classes that can run bodies from class files, 2,172 that cannot because the image substitutes them or adds fields, 187 hidden classes, 10 classes without a class file, and 1,506 methods that the image substitutes.
The IDE image was not built: how these costs scale to it is not measured.
