#include "json.h"

#include <cctype>
#include <cmath>
#include <cstdlib>

namespace ctune::json {
namespace {

struct Parser {
    const char* p;
    const char* end;
    std::string& error;

    void skipWhitespace() {
        while (p < end && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r'))
            ++p;
    }
    bool fail(const char* message) {
        error = message;
        return false;
    }
    bool consume(char c) {
        skipWhitespace();
        if (p < end && *p == c) {
            ++p;
            return true;
        }
        return false;
    }
    bool parseLiteral(const char* literal) {
        const size_t len = std::char_traits<char>::length(literal);
        if (static_cast<size_t>(end - p) < len) return false;
        for (size_t i = 0; i < len; ++i) {
            if (p[i] != literal[i]) return false;
        }
        p += len;
        return true;
    }
    bool parseString(std::string& out) {
        if (p >= end || *p != '"') return fail("expected string");
        ++p;
        out.clear();
        while (p < end && *p != '"') {
            const char c = *p++;
            if (c != '\\') {
                out.push_back(c);
                continue;
            }
            if (p >= end) return fail("unterminated escape");
            const char esc = *p++;
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    if (end - p < 4) return fail("bad unicode escape");
                    unsigned code = 0;
                    for (int i = 0; i < 4; ++i) {
                        const char h = *p++;
                        code <<= 4;
                        if (h >= '0' && h <= '9') code += static_cast<unsigned>(h - '0');
                        else if (h >= 'a' && h <= 'f') code += static_cast<unsigned>(h - 'a' + 10);
                        else if (h >= 'A' && h <= 'F') code += static_cast<unsigned>(h - 'A' + 10);
                        else return fail("bad unicode escape");
                    }
                    /* Surrogate pairs collapse to the replacement char;
                     * score ids/titles with astral characters are out of
                     * scope for the engine (UI reads manifest.json). */
                    if (code >= 0xD800 && code <= 0xDFFF) code = 0xFFFD;
                    if (code < 0x80) {
                        out.push_back(static_cast<char>(code));
                    } else if (code < 0x800) {
                        out.push_back(static_cast<char>(0xC0 | (code >> 6)));
                        out.push_back(static_cast<char>(0x80 | (code & 0x3F)));
                    } else {
                        out.push_back(static_cast<char>(0xE0 | (code >> 12)));
                        out.push_back(static_cast<char>(0x80 | ((code >> 6) & 0x3F)));
                        out.push_back(static_cast<char>(0x80 | (code & 0x3F)));
                    }
                    break;
                }
                default: return fail("bad escape");
            }
        }
        if (p >= end) return fail("unterminated string");
        ++p; /* closing quote */
        return true;
    }
    bool parseValue(Value& out, unsigned depth = 0) {
        constexpr unsigned kMaximumNesting = 64;
        if (depth > kMaximumNesting) return fail("JSON nesting is too deep");
        skipWhitespace();
        if (p >= end) return fail("unexpected end of input");
        const char c = *p;
        if (c == '{') {
            ++p;
            out.type = Value::Type::Object;
            if (consume('}')) return true;
            while (true) {
                skipWhitespace();
                std::string key;
                if (!parseString(key)) return false;
                if (!consume(':')) return fail("expected ':' in object");
                Value member;
                if (!parseValue(member, depth + 1)) return false;
                out.object.emplace_back(std::move(key), std::move(member));
                if (consume('}')) return true;
                if (!consume(',')) return fail("expected ',' in object");
            }
        }
        if (c == '[') {
            ++p;
            out.type = Value::Type::Array;
            if (consume(']')) return true;
            while (true) {
                Value element;
                if (!parseValue(element, depth + 1)) return false;
                out.array.push_back(std::move(element));
                if (consume(']')) return true;
                if (!consume(',')) return fail("expected ',' in array");
            }
        }
        if (c == '"') {
            out.type = Value::Type::String;
            return parseString(out.str);
        }
        if (parseLiteral("true")) {
            out.type = Value::Type::Bool;
            out.boolean = true;
            return true;
        }
        if (parseLiteral("false")) {
            out.type = Value::Type::Bool;
            out.boolean = false;
            return true;
        }
        if (parseLiteral("null")) {
            out.type = Value::Type::Null;
            return true;
        }
        char* number_end = nullptr;
        const double value = std::strtod(p, &number_end);
        if (number_end == p) return fail("unexpected character");
        if (!std::isfinite(value)) return fail("JSON number out of range");
        p = number_end;
        out.type = Value::Type::Number;
        out.number = value;
        return true;
    }
};

} // namespace

bool parse(const std::string& text, Value& out, std::string& error) {
    Parser parser{text.data(), text.data() + text.size(), error};
    if (!parser.parseValue(out)) return false;
    parser.skipWhitespace();
    if (parser.p != parser.end) {
        error = "trailing characters after JSON value";
        return false;
    }
    return true;
}

} // namespace ctune::json
