package test.atriasoft.archidata.checker;

import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;

/**
 * The default messages of {@link DecimalMax} and {@link DecimalMin} hold an expression language
 * expression: interpolating them needs the expression language that the validator was built
 * for. With an older one on the class path the interpolation throws a
 * {@link NoClassDefFoundError}, and a request breaking such a constraint answers 500 in place
 * of 400.
 */
public class TestValidationMessages {

	public static class Bounded {
		@DecimalMax("1.0")
		public Double upper;
		@DecimalMin("0.5")
		public Double lower;

		public Bounded(final Double upper, final Double lower) {
			this.upper = upper;
			this.lower = lower;
		}
	}

	private static String messageOf(final Bounded bean) {
		try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
			final Validator validator = factory.getValidator();
			final Set<ConstraintViolation<Bounded>> violations = validator.validate(bean);
			Assertions.assertEquals(1, violations.size());
			return violations.iterator().next().getMessage();
		}
	}

	@Test
	public void theDefaultMessageOfDecimalMaxIsInterpolated() {
		final String message = messageOf(new Bounded(1.5, null));
		Assertions.assertTrue(message.contains("1.0"), message);
		Assertions.assertFalse(message.contains("${"), message);
	}

	@Test
	public void theDefaultMessageOfDecimalMinIsInterpolated() {
		final String message = messageOf(new Bounded(null, 0.2));
		Assertions.assertTrue(message.contains("0.5"), message);
		Assertions.assertFalse(message.contains("${"), message);
	}
}
