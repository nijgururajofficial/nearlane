# Sourced by the other scripts. Fills in the default macOS locations when nothing is set.
if [[ -z "${JAVA_HOME:-}" ]]; then
  # Homebrew on Apple silicon, Homebrew on Intel, then whatever macOS knows about.
  for _java in /opt/homebrew/opt/openjdk@21 /usr/local/opt/openjdk@21; do
    [[ -d "$_java" ]] && { export JAVA_HOME="$_java/libexec/openjdk.jdk/Contents/Home"; break; }
  done
  [[ -z "${JAVA_HOME:-}" ]] && _java="$(/usr/libexec/java_home -v 21 2>/dev/null)" && export JAVA_HOME="$_java"
fi
[[ -z "${ANDROID_HOME:-}" && -d "$HOME/Library/Android/sdk" ]] && export ANDROID_HOME="$HOME/Library/Android/sdk"
true
