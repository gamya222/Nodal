package com.nodal.app.domain.usecase
import org.junit.Assert.*
import org.junit.Test
class UsernameValidatorTest { private val v=UsernameValidator(); @Test fun trims(){assertEquals("Ån",(v.validate(" Ån ") as UsernameValidation.Valid).value)} @Test fun rejectsBlank(){assertTrue(v.validate(" ") is UsernameValidation.Invalid)} @Test fun rejectsControls(){assertTrue(v.validate("a\nb") is UsernameValidation.Invalid)} }
