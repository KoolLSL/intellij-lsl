[![JetBrains Plugin Version](https://img.shields.io/jetbrains/plugin/v/34339.svg)](https://plugins.jetbrains.com/plugin/34339)
![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20macOS%20%7C%20Linux-blue)
![GitHub](https://img.shields.io/github/license/KoolLSL/intellij-lsl)

Write **LSL** (Linden Scripting Language) and **SLua** (Second Life Lua) directly inside IntelliJ IDEA, PyCharm, Android Studio, and other JetBrains
editors across Windows, macOS, and Linux.

<img src="docs/assets/Intellij-plugin.png" alt="Plugin Screenshot" width="800"/>

### Key Features

* **Project & File Organization:** Manage large multi-file projects using structured project views, shared library, local history, file comparison, GitHub integration, AI chat, and more.
* **Up-to-date language definitions:** LSL functions, constants, and events, along with SLua definitions and documentation, are downloaded from the official [Second Life language definitions](https://github.com/secondlife/lsl-definitions) project. The plugin checks for updates or can use a custom local folder instead.
* **Smart Scripting Tools:** Instant syntax highlighting, real-time error checking, smart auto-completion, and safe variable/function refactoring.
* **Code Formatting & Clean Up:** Automatically format your code, fix indentation, and keep your scripts clean and readable.
* **Advanced Preprocessor (LSL only):** Use file inclusions (`#include`), function inlining (`#inline`), and conditional blocks (`#ifdef`...) to organize large script projects and library. SLua uses the `require()` module system instead.
* **Memory Optimization (LSL only):** Before compiling, built-in constant optimization evaluates static math, replaces fixed variables, and eliminates dead code to help keep scripts within LSL's memory limits. SLua has its own methods.
* **Update scripts to in-world objects:** Explore in-world objects and update scripts to selected objects through viewer's WebSocket. Your local project remains the master source, so your code is preserved even if the in-world objects are deleted. _(Requires Second Life 26.4+. Firestorm coming soon.)_

### Auto-completion
- **LSL**

  ![LSL auto-completion](docs/assets/IntelliJ-Auto-completion.png)

- **SLua**

  ![SLua auto-completion](docs/assets/SLua-Auto-completion.png)

---

### Inspections & Errors
- **LSL**

  ![LSL inspections and errors](docs/assets/IntelliJ-Errors.png)

- **SLua**

  ![SLua inspections and errors](docs/assets/Slua-Errors.png)

---

### Quick Documentation Popup
- **LSL**

  ![LSL quick documentation popup](docs/assets/IntelliJ-Wiki-popup.png)

- **SLua**

  ![SLua quick documentation popup](docs/assets/SLua-Wiki-popup.png)

---
### Smart Refactor
![Refactor](docs/assets/IntelliJ-Refactor.png)

---
### How to Install

1. Open your JetBrains IDE such as [IntelliJ IDEA](https://www.jetbrains.com/idea/).<br><br>
 
2. Install the plugin using your preferred method:
    * [![Get Plugin on JetBrains Marketplace](https://img.shields.io/badge/Get%20Plugin-JetBrains%20Marketplace-000000?style=for-the-badge&logo=jetbrains)](https://plugins.jetbrains.com/plugin/34339)
    * **From Marketplace**: Settings > Plugins > Marketplace, search for **intellij-lsl** (or "LSL & SLua for Second Life" by Kool) > **Install**.
    * **From GitHub:**: Settings > Plugins, click the ⚙️ icon at top > **Install Plugin from Disk...** to use a
      downloaded `intellij-lsl-version.zip` from [GitHub Releases](https://github.com/KoolLSL/intellij-lsl/releases).<br><br>

3. Go in Settings > Languages &amp; Frameworks > <b>LSL</b> to review the plugin options.<br>
Type **LSL** in your IDE Settings to customize other options such as Code Style, Color Scheme, Inspections, Inlay Hints...<br><br>


#### For LSL scripts
The KoolLSL plugin works out of the box for LSL with no extra setup. See **How to Use** below.

#### For SLua scripts (additional setup required)

The KoolLSL plugin needs the companion [Luau plugin](https://plugins.jetbrains.com/plugin/24957) to which it provides the Second Life's SLua definitions. Click the link on Settings to install Luau if needed. It will install other required components, including `luau-lslp` from Johnny Morganz (the same Luau engine used by the Second Life's VS Code extension). 
The Settings > **Plugins** page should show this (LSP4IJ is only for IntelliJ Free edition):<br>
       <img src="docs/assets/Plugins.png" alt="Luau settings" width="360">
   <br><br>

1. Go in Settings > Languages &amp; Frameworks > **Luau**, verify language setup:
    <img src="docs/assets/Luau-settings.png" alt="Luau settings">
     <br><br>

2. From Settings > Languages &amp; Frameworks > **LSL**, copy <code>--definitions</code> and <code>--docs</code> full paths. They indicate where the definitions were downloaded from GitHub:
    <img src="docs/assets/LSL-settings.png" alt="Luau settings" width="800">
   <br><br>

3. Paste in Settings > Languages &amp; Frameworks > Language Servers > 
    **Luau Language Server**, for both <b>Server</b> and <b>Installer</b>, the same
 <code>--definitions</code> (including the <code>:@sl-slua</code> token) and <code>--docs</code> paths indicated on the <b>LSL</b> page: 
   <img src="docs/assets/Luau-language-server-b.png" alt="Luau settings" width="800">
   <img src="docs/assets/Luau-language-server.png" alt="Luau settings" width="800">
   <br><br>


---

### How to Use

1. **Create a Project:** Open your IDE, go to **File → New → Project...** and create an empty project, or use **File →
   New → Project from existing sources...**.
2. **Choose your language:**
   * **LSL:** Select **File → New → LSL Source Script...** to create a `.lslp` source file (for example,
     `MyScript.lslp`). Save it (`Ctrl+S`) to build it; the plugin generates an optimized, read-only `.lsl` file in the
     `/build` folder (for example, `/build/MyScript.lsl`). Right-click the `.lslp` editor tab and select
     **Open Generated .lsl** to view the output.
   * **SLua:** Select **File → New → Luau File** to create a `.luau` script. There is no separate build step: the `.luau` file is the script you use.
3. **Use your script in Second Life:** Choose the workflow that suits you:
   * **Viewer object:** Update project scripts to an in-world explored object, as described below.
   * **Firestorm:** Use the LSL preprocessor to `#include` your built `.lsl` file (i.e. `#include "MyProject/build/Script A.lsl"`), or  `.luau` file (i.e. `#include "MyProject/Script B.luau"`)
   * **Copy and paste:** Copy the script contents into the in-world editor.

### Update scripts to in-world objects

_Note: This method was introduced in late 2026 and may evolve._

Connect the IDE to your Second Life Viewer. To get started, enable it under Settings > Languages &amp; Frameworks > **LSL**, then, in the SL viewer, start **Build → Scripts → Script Editor Server**. Open the object's **Content** tab and click **Explore in IDE**.

In the IDE, click the **Viewer** widget in the bottom status bar, choose **Tools → Second Life Viewer Objects**, or open the **Second Life Viewer** tool window.

The **Auto-push matching scripts on save** option is enabled by default and remembered per project. Saving an LSL script pushes its generated `build/*.lsl` output; saving a `.luau` script pushes that source file. Matching scripts are pushed to every explored object, including linked children. If disconnected, saves are not queued for later.

Right-click a script to open its matching IDE source, start/stop/reset it, or push it manually. Select multiple script rows for the corresponding bulk actions. Right-click an object to unexplore it in this IDE session, start/stop/reset its scripts (including linked children), save it back to contents when available, or push all matching scripts in it. Unexploring hides the object and excludes it from auto-push until the viewer is disconnected or the IDE reconnects; it does not change the object's state in the viewer. Root-object menus also include viewer teleport and zoom actions. Scripts are matched by name (without the extension)—for example, `MyProject/build/Script A.lsl` matches `Script A`, and `MyProject/Script B.luau` matches `Script B`.

Right-click an `.lslp` or `.luau` source file in its editor tab or the project tree and choose the **Create ... in ...** action to create and immediately push it to the selected viewer object(s). The action is disabled when disconnected, when no viewer objects are selected, or if any selected target already contains an item with that name. LSL sources are preprocessed and their generated `build/*.lsl` output is pushed; `.luau` sources are pushed directly. The tree indicates project matches, and the activity log reports push results, ambiguous project names, warnings, and errors.

![IntelliJ-Viewer.jpg](docs/assets/IntelliJ-Viewer.jpg)

---

### Include Files (LSL only)

For LSL, you can keep common functions and constants in include files shared across your projects.

* **Create an include file (`.lslm`):** Use **File → New → LSL Module Script...** (for example, `MyLib.lslm`). You can save it in a common folder outside the project; in that case, add this folder to Content Roots in Project Structure.
* **Include it in a script:** Write `#include "MyLib.lslm"` in your `.lslp` script, or even in other `.lslm` . 

### Directives (LSL only)

* **`#define`** — Defines a constant (e.g., `#define MODEL "PRO"`). Definitions propagate to included files, so it matters whether they are placed before or after `#include`.
* **`#undef`** — Removes an existing definition (e.g., `#undef DEBUG`).
* **`#if`** — Evaluates a custom boolean expression (e.g., ``#if MODEL == "PRO"``).
* **`#ifdef`** — Includes code if an identifier is defined (e.g., `#ifdef DEBUG`).
* **`#ifndef`** — Includes code if an identifier is *not* defined (e.g., `#ifndef DEBUG`).
* **`#elif`** — Alternative conditional branch (`else if`) within a block.
* **`#else`** — Fallback branch when prior conditions fail.
* **`#endif`** — Closes an active conditional block.
* **`#inline`** — Define a reusable macro function, it will be inlined in the code instead of being called.
---

### IntelliJ vs VS Code

Both tools support LSL and SLua development, but they target different workflows.

**VS Code + the official Second Life extension** is lightweight and versatile, making it convenient for quick edits, rapid iteration, and working directly with in-world content. The workflow is more in-world objects to editor.

**IntelliJ IDEA + KoolLSL** brings the same core functionality to the JetBrains IDEs while adding advanced navigation, refactoring, inspections, project structure, local history, Git integration, and AI tooling. For larger projects, its structured project model helps keep scripts, libraries, and documentation organized in one place, making long-term maintenance easier. The workflow is more editor to in-world objects.

---

### Building the plugin (optional)

This project is open source, ready to use out of the box, and you do not need to build it for normal usage. The plugin is already available via the
JetBrains Marketplace and GitHub Releases, so building it locally is mainly for contributors who want to modify the source, or test a custom build.

1. **Open Project:** Open the repository root folder in IntelliJ IDEA (2026.2.1+).
2. **Test / Install:** In the Gradle tool window, run `Tasks -> intellij -> runIde` to launch a sandbox IDE, or
   `installPluginToIDE` to test directly in your main editor.
3. **Package:** Run `Tasks -> build -> buildPlugin` to generate the distribution `.zip` in `build/distributions/`.

---
### Issues & Feedback

> This plugin is a personal side project and may not be 100% perfect. If you run into obvious issues, please report them
> on [GitHub Issues](https://github.com/KoolLSL/intellij-lsl/issues).


Compiled and tested on **IntelliJ IDEA 2026.2.3**, **Java 21**, and **Windows 11**.

If you come from Eclipse IDE with LSLForge, IntelliJ IDEA will feel very familiar as it uses a similar project structure. Compared to LSLForge, this plugin has no internal simulator but offers smarter language tools inside the more modern JetBrains IDEs. This also makes the plugin easier to install and maintain.

SL: Kool Mekanic

<sub style="color: #6a737d;">
Second Life® and SL™ are registered trademarks of Linden Research, Inc. This plugin is an independent third-party tool and is not affiliated with, sponsored by, or endorsed by Linden Research, Inc.
</sub>
