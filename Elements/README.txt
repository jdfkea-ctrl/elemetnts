BUILD (Java 21):  mvn package   ->  target/Elements-1.0.jar  ->  put in your server's plugins folder
No PC: upload this folder to a GitHub repo, open the Actions tab, download the jar from the finished run.
Needs a Paper server (not Spigot or vanilla).

KEYS      F = ability 1 | Shift+F = ability 2 | Shift+right click = show element and energy
COMMANDS  /element info | trust <player> | untrust <player>
OP ONLY   /element set <player> <element>
          /element energy <player> <1-5>
          /element config <setting> [value]   e.g. /element config elements.light.ability2.damage 5
          /element reload
