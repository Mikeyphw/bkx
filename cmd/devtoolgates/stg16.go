package main

import (
	"encoding/json"
	"encoding/xml"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
)

const storageRosterPath = "config/storage-hosted-roster.json"
const storageResultPath = "android/BKX.Android/app/build/test-results"

var storageVariants = []string{"testEmbeddedDebugUnitTest", "testLiteDebugUnitTest"}

type storageTestID struct{ Class, Method string }

type storageRoster struct {
	Schema  string              `json:"schema"`
	Classes map[string][]string `json:"classes"`
}

func expectedStorageTests(root string) (map[storageTestID]bool, error) {
	raw, err := read(root, storageRosterPath)
	if err != nil {
		return nil, err
	}
	var roster storageRoster
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.DisallowUnknownFields()
	if err = dec.Decode(&roster); err != nil || roster.Schema != "bkx.storage-hosted-roster.v1" || len(roster.Classes) == 0 {
		return nil, fmt.Errorf("invalid storage test roster")
	}
	if err = dec.Decode(new(any)); err != io.EOF {
		return nil, fmt.Errorf("trailing storage test roster data")
	}
	expected := map[storageTestID]bool{}
	for class, methods := range roster.Classes {
		if class == "" || len(methods) == 0 {
			return nil, fmt.Errorf("empty storage test class or method set")
		}
		for _, method := range methods {
			id := storageTestID{class, method}
			if method == "" || expected[id] {
				return nil, fmt.Errorf("empty or duplicate storage test")
			}
			expected[id] = true
		}
	}
	return expected, nil
}

// Compare the independently reviewed roster to real Kotlin test wrappers,
// not just an asserted count or the tests that happened to execute.
func storageSourceTests(root string) (map[storageTestID]bool, error) {
	pkg := regexp.MustCompile(`(?m)^package ([^\s]+)$`)
	method := regexp.MustCompile(`@Test\s+fun\s+(\w+)\(`)
	base := "android/BKX.Android/app/src/test/java/com/mikeyphw/bkx/android"
	actual := map[storageTestID]bool{}
	for _, sub := range []string{"core/files", "root"} {
		files, err := filepath.Glob(filepath.Join(root, base, sub, "*BehaviorTest.kt"))
		if err != nil || len(files) == 0 {
			return nil, fmt.Errorf("storage wrapper inventory missing: %s", sub)
		}
		for _, file := range files {
			rel, err := filepath.Rel(root, file)
			if err != nil {
				return nil, err
			}
			s, err := read(root, rel)
			if err != nil {
				return nil, err
			}
			p, methods := pkg.FindStringSubmatch(s), method.FindAllStringSubmatch(s, -1)
			if len(p) != 2 || len(methods) == 0 {
				return nil, fmt.Errorf("storage wrapper has no reviewed methods: %s", rel)
			}
			for _, m := range methods {
				id := storageTestID{p[1] + "." + strings.TrimSuffix(filepath.Base(file), ".kt"), m[1]}
				if actual[id] {
					return nil, fmt.Errorf("duplicate storage wrapper method")
				}
				actual[id] = true
			}
		}
	}
	return actual, nil
}

func storageRosterMatchesSource(root string) (map[storageTestID]bool, error) {
	expected, err := expectedStorageTests(root)
	if err != nil {
		return nil, err
	}
	actual, err := storageSourceTests(root)
	if err != nil {
		return nil, err
	}
	if len(expected) != len(actual) {
		return nil, fmt.Errorf("storage source roster count differs")
	}
	for id := range expected {
		if !actual[id] {
			return nil, fmt.Errorf("storage source roster differs: %s.%s", id.Class, id.Method)
		}
	}
	return expected, nil
}

type junitStorageCase struct {
	Class   string    `xml:"classname,attr"`
	Method  string    `xml:"name,attr"`
	Failure *struct{} `xml:"failure"`
	Error   *struct{} `xml:"error"`
	Skipped *struct{} `xml:"skipped"`
}

type junitStorageSuite struct {
	XMLName xml.Name           `xml:"testsuite"`
	Cases   []junitStorageCase `xml:"testcase"`
}

func verifyStorageResultDir(dir string, expected map[storageTestID]bool) (int, error) {
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return 0, fmt.Errorf("missing regular Gradle result directory")
	}
	files, err := filepath.Glob(filepath.Join(dir, "TEST-*.xml"))
	if err != nil {
		return 0, err
	}
	seen := map[storageTestID]bool{}
	for _, f := range files {
		info, err := os.Lstat(f)
		if err != nil || !info.Mode().IsRegular() || info.Size() <= 0 || info.Size() > 16*1024*1024 {
			return 0, fmt.Errorf("invalid JUnit report")
		}
		raw, err := os.ReadFile(f)
		if err != nil {
			return 0, err
		}
		var suite junitStorageSuite
		if err = xml.Unmarshal(raw, &suite); err != nil {
			return 0, fmt.Errorf("malformed JUnit report: %w", err)
		}
		for _, c := range suite.Cases {
			id := storageTestID{c.Class, c.Method}
			if !expected[id] {
				continue
			}
			if seen[id] || c.Failure != nil || c.Error != nil || c.Skipped != nil {
				return 0, fmt.Errorf("duplicate or unsuccessful storage test: %s.%s", id.Class, id.Method)
			}
			seen[id] = true
		}
	}
	var missing []string
	for id := range expected {
		if !seen[id] {
			missing = append(missing, id.Class+"."+id.Method)
		}
	}
	if len(missing) > 0 {
		sort.Strings(missing)
		return 0, fmt.Errorf("missing storage test results: %s", strings.Join(missing, ", "))
	}
	return len(seen), nil
}

func verifyStorageHosted(root string) error {
	expected, err := storageRosterMatchesSource(root)
	if err != nil {
		return err
	}
	for _, variant := range storageVariants {
		count, err := verifyStorageResultDir(filepath.Join(root, storageResultPath, variant), expected)
		if err != nil {
			return fmt.Errorf("%s: %w", variant, err)
		}
		fmt.Printf("%s: %d reviewed tests present and successful\n", variant, count)
	}
	fmt.Println("PASS_STG16_STORAGE_ROSTER_LOCAL_XML_ONLY_NOT_CI24_OR_DEVICE_OR_RELEASE")
	return nil
}
