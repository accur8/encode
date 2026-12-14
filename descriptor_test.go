package encode

import (
	"strings"
	"testing"
)

// TestDescriptorOfDescriptor: the type Descriptor describes itself, and reads back from both forms.
func TestDescriptorOfDescriptor(t *testing.T) {
	d := descriptorOfDescriptor()
	text, err := d.JSON()
	if err != nil {
		t.Fatal(err)
	}
	back, err := ReadDescriptorJSON(text)
	if err != nil {
		t.Fatal(err)
	}
	s, err := Compile(back)
	if err != nil {
		t.Fatal(err)
	}
	if s.CanonicalText() != DescriptorSchema().CanonicalText() {
		t.Errorf("read back as %s; want %s", s.CanonicalText(), DescriptorSchema().CanonicalText())
	}
	want := "record{root:enum{bool,bytes,date,duration,int,json,list(of:^0),map(key:^0,value:^0),money,named(name:str),null,num,str,time,timestamp,union(members:[^0])}," +
		"types:[record{is:enum{enum(cases:[record{fields:[record{aliases:[str]|null,default:record{value:json}|null,name:str,type:enum{bool,bytes,date,duration,int,json,list(of:^0),map(key:^0,value:^0),money,named(name:str),null,num,str,time,timestamp,union(members:[^0])}}]|null,name:str}])," +
		"over(carrier:enum{bool,bytes,date,duration,int,json,list(of:^0),map(key:^0,value:^0),money,named(name:str),null,num,str,time,timestamp,union(members:[^0])})," +
		"record(fields:[record{aliases:[str]|null,default:record{value:json}|null,name:str,type:enum{bool,bytes,date,duration,int,json,list(of:^0),map(key:^0,value:^0),money,named(name:str),null,num,str,time,timestamp,union(members:[^0])}}])},name:str}]}"
	if s.CanonicalText() != want {
		t.Errorf("the canonical text of Descriptor is\n%s\nwant\n%s", s.CanonicalText(), want)
	}
}

// TestDescriptorRefused: descriptors Compile does not take, and why.
func TestDescriptorRefused(t *testing.T) {
	for text, want := range map[string]string{
		`{"types":[],"root":{"case":"Named","name":"Missing"}}`:                                                                                                                           "does not declare",
		`{"types":[],"root":"Null"}`:                                                                                                                                                      "Null is a type only as a member",
		`{"types":[],"root":{"case":"Union","members":["Str"]}}`:                                                                                                                          "a union of the one member Str",
		`{"types":[],"root":{"case":"Union","members":["Str",{"case":"List","of":"Int"}]}}`:                                                                                               "only through a declared type",
		`{"types":[],"root":{"case":"Map","key":"Bool","value":"Int"}}`:                                                                                                                   "a Map's key is Str or Int",
		`{"types":[{"name":"A","is":{"case":"Over","carrier":{"case":"Named","name":"a"}}}],"root":{"case":"Named","name":"A"}}`:                                                          "is over itself",
		`{"types":[{"name":"A","is":{"case":"Over","carrier":"Str"}},{"name":"a","is":{"case":"Over","carrier":"Int"}}],"root":"Str"}`:                                                    "which are one name",
		`{"types":[{"name":"R","is":{"case":"Record","fields":[{"name":"x","type":"Int","default":{"value":"no"}}]}}],"root":{"case":"Named","name":"R"}}`:                                "R.x: the default",
		`{"types":[{"name":"R","is":{"case":"Record","fields":[{"name":"x","type":"Int","default":null},{"name":"X","type":"Int","default":null}]}}],"root":{"case":"Named","name":"R"}}`: "declared twice",
		`{"types":[{"name":"E","is":{"case":"Enum","cases":[]}}],"root":{"case":"Named","name":"E"}}`:                                                                                     "an enum with no case",
	} {
		d, err := ReadDescriptorJSON([]byte(text))
		if err == nil {
			_, err = Compile(d)
		}
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: %v; want %q", text, err, want)
		}
	}
}
