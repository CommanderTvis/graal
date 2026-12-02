#!/usr/bin/env python3
"""Applies the parts of JetBrains Runtime that the JBR API cases need to sources of a stock JDK.

usage: graft.py <jbr-source-root> <jdk-sources> <output>

<jdk-sources> holds java.base/ and java.desktop/ files extracted from the src.zip of the JDK that builds the image.
Writes the changed files under <output>/java.base/ and <output>/java.desktop/, with the same relative paths.
"""

import sys
from pathlib import Path


def replace_once(text: str, old: str, new: str, what: str) -> str:
    if text.count(old) != 1:
        sys.exit(f"graft.py: cannot place {what}: expected one '{old.strip()}'")
    return text.replace(old, new)


def block(text: str, start: str, end: str, what: str) -> str:
    """The lines of text from the line that contains start up to the line that contains end, excluded."""
    lines = text.splitlines(keepends=True)
    first = [i for i, line in enumerate(lines) if start in line]
    last = [i for i, line in enumerate(lines) if end in line]
    if len(first) != 1 or len(last) != 1 or last[0] <= first[0]:
        sys.exit(f"graft.py: cannot find {what} in the JBR sources")
    return "".join(lines[first[0]:last[0]])


def main() -> None:
    jbr, jdk, out = (Path(argument) for argument in sys.argv[1:4])

    # JBR's change of jdk.internal.access.JavaLangInvokeAccess: ProxyRepository asks it for a lookup with full privileges.
    path = "java.base/jdk/internal/access/JavaLangInvokeAccess.java"
    text = (jdk / path).read_text()
    text = replace_once(text, "\nimport java.lang.invoke.MethodHandle;\n",
                        "\nimport java.lang.invoke.MethodHandle;\nimport java.lang.invoke.MethodHandles.Lookup;\n", "an import")
    head, _, _ = text.rstrip().rpartition("}")
    text = head + "\n    /**\n     * Returns a lookup object corresponding to given class with full access privileges.\n" \
                  "     */\n    Lookup lookupIn(Class<?> lookupClass);\n}\n"
    (out / path).parent.mkdir(parents=True, exist_ok=True)
    (out / path).write_text(text)

    path = "java.base/java/lang/invoke/MethodHandleImpl.java"
    text = (jdk / path).read_text()
    text = replace_once(text, "SharedSecrets.setJavaLangInvokeAccess(new JavaLangInvokeAccess() {\n",
                        "SharedSecrets.setJavaLangInvokeAccess(new JavaLangInvokeAccess() {\n"
                        "            @Override\n            public Lookup lookupIn(Class<?> lookupClass) {\n"
                        "                return IMPL_LOOKUP.in(lookupClass);\n            }\n\n", "lookupIn")
    (out / path).parent.mkdir(parents=True, exist_ok=True)
    (out / path).write_text(text)

    # The Java side of WindowDecorations, as JBR's java.awt.Window has it. Component of a stock JDK does not declare
    # updateCustomTitleBarHitTest, which JBR's Window overrides; nothing in the stock JDK calls it.
    path = "java.desktop/java/awt/Window.java"
    decorations = block((jbr / "src/java.desktop/share/classes/java/awt/Window.java").read_text(),
                        "Custom title bar support", "JBR stuff", "the custom title bar of java.awt.Window")
    decorations = replace_once(decorations, "    @Override\n    Window updateCustomTitleBarHitTest(",
                               "    Window updateCustomTitleBarHitTest(", "updateCustomTitleBarHitTest")
    text = (jdk / path).read_text()
    text = replace_once(text, "\nimport java.awt.peer.ComponentPeer;\n",
                        "\nimport java.awt.peer.ComponentPeer;\nimport java.lang.annotation.Native;\nimport java.util.Collections;\n"
                        "import java.util.HashMap;\nimport java.util.Map;\nimport java.util.Objects;\n"
                        "import com.jetbrains.exported.JBRApi;\n", "the imports of Window")
    text = replace_once(text, "\n} // class Window\n", "\n" + decorations + "} // class Window\n", "the end of Window")
    (out / path).parent.mkdir(parents=True, exist_ok=True)
    (out / path).write_text(text)


if __name__ == "__main__":
    main()
