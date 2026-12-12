package keg.derivation

inline def routes(): Seq[keg.model.Endpoint] = ${keg.derivation.routesImpl()}
