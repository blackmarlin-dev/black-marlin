package {{pkg}};

import java.util.List;

/** New recovery codes to show once, or empty when the account keeps its existing ones. */
public record RecoveryCodes(List<String> recoveryCodes) {
}
