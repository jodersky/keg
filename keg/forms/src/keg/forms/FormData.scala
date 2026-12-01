package keg.forms

import keg.util.MultiDict

/** Raw form data, as transmitted in a form submission.
  *
  * A form may contain several fields with the same name, for example a group
  * of checkboxes or a `<select multiple>`. `fields(name)` and
  * `fields.get(name)` return the first value; `fields.getAll(name)` returns
  * all of them, in order.
  */
case class FormData(fields: MultiDict[String, String])
