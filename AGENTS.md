# Project Genesis: local work boundaries

The user explicitly requires autonomous work to stay inside this project workspace.

- Write only inside the project. Do not change Windows system files, personal documents,
  other projects or security settings.
- Do not install software or run administrator commands without explicit approval.
- Do not expand tool permissions automatically. If restricted execution blocks work,
  record the exact problem and continue independent safe tasks. Ask separately before
  any needed permission expansion; permission to use Minecraft alone is not blanket
  permission to modify the computer.
- Do not use paid GPU, external APIs or cloud services without an established budget.
- Create a Git checkpoint before major changes. If the primary `.git` is read-only,
  a separate checkpoint Git directory within `runs/checkpoints/` can preserve selected
  project sources without touching that repository's metadata.
- Avoid unnecessary deletion. Preserve test failures, logs and real experiment data;
  use new output directories instead of overwriting previous runs.
- Bound CPU, heap and execution time. Stop a failing or unresponsive experiment;
  inspect the cause before retrying. Do not run multiple heavy Gradle/Minecraft jobs.
- Use existing local tools and cached dependencies. `scripts/gradle-local.cmd` selects
  offline operation, project-local cache/temp files and bounded Gradle resources.
- Treat core simulations, physical Minecraft tests, disk replay and in-memory replay
  as different evidence. State exactly which ran. Label log visualizations clearly;
  never present them as Minecraft gameplay recordings or invented experiments.

Current scope/results and unresolved restrictions: `reports/NIGHT_EXPERIMENT.md`.
