#pragma once

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

namespace ctune::json {

/* Minimal JSON value + recursive-descent parser. libctune deliberately
 * carries no third-party JSON dependency; score.json only needs this
 * subset. Object member order is preserved (segment order matters). */
struct Value {
    enum class Type { Null, Bool, Number, String, Array, Object };

    Type type = Type::Null;
    bool boolean = false;
    double number = 0.0;
    std::string str;
    std::vector<Value> array;
    std::vector<std::pair<std::string, Value>> object;

    const Value* find(const char* key) const {
        if (type != Type::Object) return nullptr;
        for (const auto& member : object) {
            if (member.first == key) return &member.second;
        }
        return nullptr;
    }
    bool isObject() const { return type == Type::Object; }
    bool isArray() const { return type == Type::Array; }
    bool isString() const { return type == Type::String; }
    bool isNumber() const { return type == Type::Number; }
    double numberOr(double fallback) const {
        return type == Type::Number ? number : fallback;
    }
    std::string stringOr(const std::string& fallback) const {
        return type == Type::String ? str : fallback;
    }
};

/* Returns false and sets error on malformed input. */
bool parse(const std::string& text, Value& out, std::string& error);

} // namespace ctune::json
