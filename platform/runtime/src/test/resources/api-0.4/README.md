# A plugin built against api 0.4

`rail8-plugin-webhook.jar` is the sample webhook plugin (`examples/webhook-plugin`) as it was built against api 0.4,
from commit `ad6f349` of this repository, with `./mvnw -pl :rail8-plugin-webhook -am package -DskipTests`. It stays
unchanged: a node of api 0.5 loads it and runs the sample's flow through it, which proves that a plugin compiled
against api 0.4 links and runs on that node while the shipped components move onto the adapter contract.
