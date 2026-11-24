# Recipe: a new option

Read this page before you add an option to the extension or the proxy, such as `switchyard.drain.time`.
The [reference](../../reference.md#options-of-the-extension) lists every option.

1. **Spec and decisions.** The feature's spec names the option, its default, its unit and what it changes; choose a default that works without setting it ([new requirement](new-requirement.md)).
2. **Name**: `switchyard.<area>.<name>` for both; the extension reads it through its Keycloak provider options and warns about an unknown one with the closest name, and the proxy reads it through its configuration mapping, which rejects an unknown one.
3. **Validation**: an invalid value fails with a message that names the option and the allowed values; a removed option gets an entry in the extension's list of removed options, so its warning says what replaces it.
4. **Sandbox and examples**: set it in `dev/` and the examples only when its default does not fit them.
5. **Tests**: a unit test for the default, a set value and an invalid one; the reference page's unit test in the module fails until the page lists the option.
6. **Docs**: the [reference](../../reference.md) with the default and the unit, and the operations guide where an operator decides on it.
7. **Release notes**: a line in the coming release's notes under `docs/release-notes/`, with the option's name.
