# Contributing to Pulse

Use Python 3.10 or newer for PulseBench and Java 21 for the TCP monitor. Run `python3 -m unittest discover -s tests -v` and `bash test.sh` for changes in the corresponding components.

For a benchmark change, document which cohort informed the decision and include the baseline, candidate metrics and command needed to reproduce them. Keep features bounded by the time they would be available online. If a change revises a label, feature, generator or split, bump the benchmark version and explain which results can still be compared.

Use generated data or sanitized traces in issues and contributions. Keep endpoint addresses, production SQLite databases and local configuration outside commits.
