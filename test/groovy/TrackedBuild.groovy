/** A currentBuild whose currentResult follows result, as Jenkins' does. */
class TrackedBuild extends LinkedHashMap {
    @Override
    Object put(Object key, Object value) {
        if (key == 'result') {
            super.put('currentResult', value)
        }
        return super.put(key, value)
    }

    static void install(Binding binding) {
        TrackedBuild build = new TrackedBuild()
        build.putAll(binding.getVariable('currentBuild'))
        binding.setVariable('currentBuild', build)
    }
}
