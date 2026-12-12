# Contributing

Thanks for your interest in Trial Conduct. Bug reports, feedback and pull requests are welcome.

## Where to contribute

- **Ontology, rules, importers and the synthetic study** live in [Trial Conduct Core](core/) (Apache 2.0). Please send
  those changes there.
- **The application** (this repository, outside `core/`) is under the [Business Source License 1.1](LICENSE).

## Licence of contributions

By contributing to this repository, you agree that your contribution is licensed under the same terms as the files
you change, and that the Licensor may distribute it under the Business Source License 1.1, its Change License
(Apache 2.0), and commercial licences for the Licensed Work.

## Sign your commits (DCO)

Every commit must be signed off under the [Developer Certificate of Origin 1.1](https://developercertificate.org/).
Add the sign-off with `git commit -s`, which appends:

```
Signed-off-by: Your Name <you@example.com>
```

Use your real name. Pull requests with unsigned commits can't be merged.

## Before you open a pull request

- Build with `mvn -q package` in `app/` and check that the app starts.
- Don't add patient data, customer data, secrets or licensed dictionary content (such as MedDRA).
