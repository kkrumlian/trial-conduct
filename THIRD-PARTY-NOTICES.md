# Third-party notices

Trial Conduct is licensed under the Business Source License 1.1 (see [LICENSE](LICENSE)). It includes or depends on
the components below, each under its own licence. None is copyleft. Licence texts and NOTICE files ship inside each
jar's `META-INF/` and in the vendored files' headers; keep them with any copy you distribute.

## Trial Conduct Core (`core/`)

Apache License 2.0, with its own [NOTICE](core/NOTICE) (CDISC USDM example under CC-BY 4.0, HL7 examples under CC0).

## Java libraries (shipped in `lib/`)

| Component | Licence |
|---|---|
| ArcadeDB engine | Apache 2.0 (keep ArcadeDB's NOTICE) |
| Apache Lucene (core, analysis-common, facet, queries, queryparser, sandbox, spatial-extras, spatial3d) | Apache 2.0 |
| Jackson (core, databind, annotations) | Apache 2.0 |
| Neo4j Java driver and Bolt connection libraries (client only, for remote mode) | Apache 2.0 |
| Netty | Apache 2.0 |
| Project Reactor (reactor-core) | Apache 2.0 |
| Reactive Streams | MIT-0 |
| Agrona, Disruptor, Commons Math 3, Error Prone annotations, Gson, JVector, LZ4 Java, S2 Geometry, Spatial4j, SnakeYAML | Apache 2.0 |
| GraalVM Polyglot, Truffle, GraalJS and support libraries (polyglot, truffle-api/compiler/runtime, js-language, regex, collections, word, nativeimage, jniutils, graal-sdk, xz) | Universal Permissive License 1.0 |
| ICU4J (GraalVM build) | Unicode License v3 |
| ANTLR 4 runtime | BSD-3-Clause |
| JTS Topology Suite | EPL 2.0 or EDL 1.0 (used under EDL 1.0) |
| SLF4J (api, nop) | MIT |

## Browser libraries (`app/src/main/resources/static/vendor/`)

| Component | Licence |
|---|---|
| marked 12.0.2 | MIT |
| DOMPurify 3.5.0 | Apache 2.0 or MPL 2.0 (used under Apache 2.0) |
| Cytoscape.js 3.30.2 | MIT |
| A2UI renderer bundle: @a2ui/lit, @a2ui/web_core, signal-polyfill | Apache 2.0 |
| A2UI renderer bundle: Lit (lit, lit-html, lit-element, @lit/reactive-element, @lit/context, @lit-labs/signals) | BSD-3-Clause |
| A2UI renderer bundle: Zod, signal-utils, @preact/signals-core, validate-color | MIT |
| A2UI renderer bundle: zod-to-json-schema | ISC |

## Docker image

The image adds Eclipse Temurin 21 JRE (GPLv2 with Classpath Exception), Python 3 (PSF licence), rdflib (BSD-3-Clause)
and PyYAML (MIT). The JRE and Python run as separate programs and aren't combined with the Licensed Work.

## Not included

MedDRA and other licensed coding dictionaries are not included; users supply their own licensed copies.
